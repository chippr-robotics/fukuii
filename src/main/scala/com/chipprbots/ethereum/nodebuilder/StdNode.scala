package com.chipprbots.ethereum.nodebuilder

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.SupervisorStrategy
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.chipprbots.ethereum.admin.AdminHttpServer
import com.chipprbots.ethereum.admin.FleetMetrics
import com.chipprbots.ethereum.admin.LifecycleError
import com.chipprbots.ethereum.admin.LifecycleState
import com.chipprbots.ethereum.blockchain.sync.BackgroundAudit
import com.chipprbots.ethereum.blockchain.sync.StoredBodyCheck
import com.chipprbots.ethereum.blockchain.sync.StoredBodyRepair
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics
import com.chipprbots.ethereum.chainspec.DatadirCompatibility
import com.chipprbots.ethereum.consensus.engine.EngineApiHttpServer
import com.chipprbots.ethereum.consensus.engine.EngineApiMetrics
import com.chipprbots.ethereum.consensus.mining.StdMiningBuilder
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.consensus.pow.PoWMiningMetrics
import com.chipprbots.ethereum.console.AuditReading
import com.chipprbots.ethereum.console.AuditSample
import com.chipprbots.ethereum.console.ChainFacts
import com.chipprbots.ethereum.console.ChainLookups
import com.chipprbots.ethereum.console.ChainReads
import com.chipprbots.ethereum.console.ForkChoiceHashes
import com.chipprbots.ethereum.console.MinerRow
import com.chipprbots.ethereum.console.NodeSettings
import com.chipprbots.ethereum.console.NodeStatusSnapshot
import com.chipprbots.ethereum.console.StartupPhase
import com.chipprbots.ethereum.console.StorageRead
import com.chipprbots.ethereum.console.StorageReader
import com.chipprbots.ethereum.console.StorageSample
import com.chipprbots.ethereum.console.StorageSources
import com.chipprbots.ethereum.console.StratumReader
import com.chipprbots.ethereum.console.StratumSample
import com.chipprbots.ethereum.console.Tui
import com.chipprbots.ethereum.console.TuiProbeThread
import com.chipprbots.ethereum.console.TuiStatusProbe
import com.chipprbots.ethereum.console.TuiUpdater
import com.chipprbots.ethereum.console.TuiView
import com.chipprbots.ethereum.db.dataSource.RocksDbCacheMetrics
import com.chipprbots.ethereum.db.dataSource.WriteBackDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.domain.BestMappingRepair
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.StateReconciliation
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.jsonrpc.CanonicalTxLookup
import com.chipprbots.ethereum.jsonrpc.server.RpcExposureCheck
import com.chipprbots.ethereum.metrics.Metrics
import com.chipprbots.ethereum.metrics.MetricsConfig
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.ServerActor
import com.chipprbots.ethereum.network.StaticNodesLoader
import com.chipprbots.ethereum.network.discovery.LocalEndpoints
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager
import com.chipprbots.ethereum.nodebuilder.tooling.PeriodicConsistencyCheck
import com.chipprbots.ethereum.nodebuilder.tooling.StorageConsistencyChecker
import com.chipprbots.ethereum.tls.TlsConfig
import com.chipprbots.ethereum.tls.TlsStartupCheck
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.TxPoolMetrics
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.utils.NetworkType

/** A standard node is everything Ethereum prescribes except the mining algorithm, which is plugged in dynamically.
  *
  * The design is historically related to the initial cake-pattern-based
  * [[com.chipprbots.ethereum.nodebuilder.Node Node]].
  *
  * @see
  *   [[com.chipprbots.ethereum.nodebuilder.Node Node]]
  */
abstract class BaseNode extends Node:

  // Set on the thread that starts the node, read by the shutdown hook's.
  @volatile private var tuiUpdater: Option[TuiUpdater] = None
  @volatile private var tuiProbe: Option[TuiProbeThread] = None

  /** The admin server once its start began: the stop closes it, and a node whose start was refused earlier has none to
    * close (it must not be built for the stop).
    */
  @volatile private var adminServerStarted: Option[AdminHttpServer] = None

  /** The TUI's latest status snapshot: [[TuiProbeThread]] publishes it, the frame loop reads it (spec 027 FR-011). */
  private val tuiSnapshots = new AtomicReference[Option[NodeStatusSnapshot]](None)

  // Secondary ActorSystem hosting the periodic DB consistency check (see startPeriodicDBConsistencyCheck).
  // Retained so shutdown() can terminate it — otherwise its dispatcher threads outlive node death.
  private var periodicConsistencyCheckSystem: Option[ActorSystem[?]] = None

  /** What this process's role binds and starts (spec 023 S3, `contracts/role-matrix.md`). */
  private lazy val roleProfile: RoleProfile = RoleProfile.of(instanceConfig.role)

  /** The start: [[StartPlan.steps]] for this role, executed in order. On `ingest` it is the start as it was before
    * roles; why each step is where it is, is said at its case in [[execute]] and in [[StartPlan.steps]].
    */
  def start(): Unit =
    // spec 023 T065: an ingest datadir with `fleet.fenced` starts fenced; read before anything starts
    val fenced = roleProfile.role == com.chipprbots.ethereum.utils.Role.Ingest &&
      storagesInstance.storages.appStateStorage.isFenced()
    if roleProfile.startsSync then registerSyncPauseOnDrain()
    StartPlan
      .steps(roleProfile, StdNode.engineApiBindsLast(readinessPort, engineApiConfig.port), fenced)
      .foreach(execute)

  /** The node's fence steps (spec 023 S5b-4): what `LifecycleController.fence` and `unfence` drive. */
  override protected lazy val fenceSteps: NodeFenceSteps =
    new NodeFenceSteps(
      fenceSignal,
      miningQuiesce,
      engineApiListener,
      () => clearEnginePayloads(),
      stateRecovery,
      pause = deadline => askSync[SyncProtocol.Paused.type](deadline)(SyncProtocol.Pause(_)),
      resume = deadline => askSync[SyncProtocol.Resumed.type](deadline)(SyncProtocol.Resume(_)),
      // step 5: no writer is inside the chain insert lock when the hooks save their positions (forge W4). Nothing is
      // done under it: every commit of the state is on disk when it returns
      exclusively = wait => com.chipprbots.ethereum.ledger.ChainInsertLock.tryExclusive(wait)(()),
      appState = storagesInstance.storages.appStateStorage,
      testImports = testImportGate,
      unpausable = unpausableWork
    )

  /** Asks the sync controller, and waits for its answer at most `deadline` (a timeout is a `TimeoutException`). */
  private def askSync[A](deadline: FiniteDuration)(
      make: org.apache.pekko.actor.typed.ActorRef[A] => SyncProtocol.SyncProtocolMsg
  ): cats.effect.IO[Unit] =
    import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
    syncController
      .askForTyped[A](replyTo => SyncController.WrappedSyncProtocol(make(replyTo)))(using
        org.apache.pekko.util.Timeout(deadline),
        system.scheduler
      )
      .void

  /** The drain's pause (contracts/admin-api.md, drain: "on `ingest`, `SyncProtocol.Pause` is sent"; the Pause half of
    * T067): the block being imported finishes and no new import starts. Sent, not awaited: the drain waits for the RPC
    * requests in flight, and the stop that follows stops the sync whatever it is doing.
    */
  private def registerSyncPauseOnDrain(): Unit =
    lifecycleController.registerDrainable(new com.chipprbots.ethereum.admin.Drainable:
      def name: String = "sync pause"
      def onDrain: cats.effect.IO[Unit] = cats.effect.IO {
        syncController ! SyncController.WrappedSyncProtocol(SyncProtocol.Pause(system.ignoreRef))
      }
    )

  /** A fenced start (spec 023 T065), after the metrics client and before any repair, P2P or RPC: the fence signal up,
    * the lifecycle `Fenced` (so the admin listener's first answer says so), and the state recovery refusing requests.
    * The sync, the Engine API listener, the miner and stratum are left for the first unfence; the chain file import is
    * not run.
    */
  private def enterFence(): Unit =
    fenceSignal.raise(): Unit
    lifecycleController.startFenced(): Unit
    stateRecovery.foreach(_.refuseNew())
    log.warn("starting FENCED: no import, no export, Engine API not bound; POST /lifecycle/unfence to resume")
    // the start-up repairs still run (they finish what a crash left, fetching nothing); the chain file does not (N4)
    scala.util.Try(instanceConfig.config.getString("import-chain-file")).toOption.foreach { path =>
      log.warn(
        s"starting FENCED: the chain file $path (fukuii.import-chain-file) is not imported; unfencing does not import it"
      )
    }

  // the fence's step 1 may have run while the miner or stratum started: stopped here, recorded as running, so that the
  // unfence starts them again
  private def quiesceIfFencedMeanwhile(what: String): Unit =
    if fenceSignal.isFenced then
      log.warn(s"The node was fenced while $what started: stopping it until the unfence")
      // an unfence that lowered the fence meanwhile refuses the quiesce: then nothing is to be stopped
      miningQuiesce.quiesce().attempt.unsafeRunSync()(using IORuntime.global) match
        case Left(e) if fenceSignal.isFenced => log.error(s"$what could not be stopped while the node is fenced", e)
        case _                               => ()

  private def execute(step: StartStep): Unit = step match
    // B-246: the Engine API's JWT secret is resolved before anything starts. A refused file is an
    // EngineApiStartupRefusal here, which the caller turns into one clear line and exit 1, not a stack trace from
    // phase 3 with P2P and discovery already up.
    case StartStep.CheckEngineApiSecret => StdNode.failIfRefused(engineApiJwtAuthenticator)
    // A static node or bootnode that is not on the enabled node allowlist refuses the start too (spec 030 FR-053),
    // before any listener or the P2P server starts.
    case StartStep.CheckNodeAllowlist => StdNode.failIfRefused(nodeAllowlistStore)
    // B-1145: before the checks below, which write a record of the chain, the history policy's cutoff and the
    // transaction-index window
    case StartStep.RefuseUnfinishedImport => refuseAnUnfinishedImport()
    // spec 024 DC-6: a datadir made for another chain, or one whose recorded fork schedule moved an activation the head
    // has passed, refuses the start here, before any repair or store writer touches it.
    case StartStep.CheckDatadirChainRecord => checkDatadirChainRecord()
    // The history policy (spec 018 C9 decision 3, Bc-B1): a refused policy, or one this datadir cannot keep, refuses the
    // start here, before the metrics listener, any start-up repair or store writer, P2P and the RPC servers. Only the
    // datadir's open and AppState reads have happened. On a start, the cutoff is recorded here, before the stored-body
    // repair and the chain import, which read the floor.
    case StartStep.CheckHistory => checkHistoryAtStart()
    // spec 030 FR-010: every TLS listener's material is validated before the first port binds. The first failure is the
    // refusal, so a listener never comes up half-configured next to one that did.
    case StartStep.CheckTls => checkTlsAtStart()
    // spec 031 S2 (B-771): the dark stratum JobManager's keys, and the chain it may run on, before anything binds
    case StartStep.CheckStratumJobs => checkStratumJobsAtStart()
    // spec 036: a bad `fukuii.fork-banner` refuses the start here, not after the listeners are up
    case StartStep.CheckForkBanner => checkForkBannerAtStart()
    // the identity-rules file reloads from here on (spec 030 FR-033); each TLS listener registers itself as it binds
    case StartStep.StartIdentityReload => startIdentityReload()
    // Phase 0: the TUI's frames, so its splash and "starting node" move while the node starts. The probe that feeds it
    // starts in phase 6, once the actors it asks exist.
    case StartStep.StartTuiFrames => startTuiFrames()
    // Phase 1: essential initialization (must complete before anything else)
    case StartStep.StartMetricsClient => startMetricsClient()
    // On the unified state layout the best block and the index are the held block's, made so before anything reads
    // them (spec 018 C4b part 4): the hash layout's two repairs trust the best block or the index, and would undo it.
    case StartStep.RepairsAtStart =>
      StdNode.repairsAtStart(blockchainReader.holdsStateInPlace)(
        onUnified = () =>
          // a clear of the state that a kill interrupted is finished first: its rows are deleted before the state is
          // looked at (spec 018 C5a part 3). It refuses a datadir that has the mark of one and a state.
          refuseSnapRepairOnTheGuard()
          finishPendingStateClear()
          forgetGivenUpBranchesIfAsked()
          reconcileState()
        ,
        onHash = () =>
          fixDatabase()
          repairBestBlockMapping() // before any server binds, so no newPayload/FCU races the read-then-write
      )
    case StartStep.LoadGenesisData => loadGenesisData()
    // after the genesis is stored: a first start, or a datadir from before spec 024
    case StartStep.RecordDatadirChain => recordDatadirChain()
    // after genesis is loaded, before the sync controller reads the backfill cursors
    case StartStep.RepairStoredBodies => repairStoredBodies()
    // after the body repair (it may lower the body cursor), before P2P and RPC read the range
    case StartStep.DeriveHistoryRange => deriveHistoryRange()
    // must complete before APIs so queries return chain data
    case StartStep.ImportChainData => importChainData()
    // after the genesis and a chain file: what they leave is what syncs
    case StartStep.RefuseRegularSyncWithNoState => refuseRegularSyncWithNoStateOnTheGuard()
    // the admin listener (spec 023 S4): every role, before P2P and the RPC servers; a bind failure refuses the start
    case StartStep.StartAdminServer => startAdminServer()
    // Phase 2: P2P networking — bind discovery + TCP server BEFORE the user-facing APIs come up. Hive's client
    // readiness check is on the RPC port (8545); if we bring up RPC first, hive starts probing UDP 30303 (discovery)
    // before our discovery service has bound. Race is small but real and shows up as i/o-timeout failures in the discv4
    // hive suite.
    case StartStep.StartAllowlistReload  => startAllowlistReload()
    case StartStep.StartServer           => startServer()
    case StartStep.LoadStaticNodes       => loadStaticNodes()
    case StartStep.StartPortForwarding   => startPortForwarding(): Unit
    case StartStep.StartPeerManager      => startPeerManager()
    case StartStep.StartDiscoveryManager => startDiscoveryManager()
    // Phase 3: API servers (user-facing, ready as early as possible).
    //
    // Bind the p2p import path's invalid-chain channel first. It must be live before startSyncController(), or a
    // consensus-invalid block imported in the first moments of sync would be rejected with no way to tell the CL. A
    // no-op when the Engine API is disabled, and for the same reason: see EngineApiBuilder.bindInvalidChainReporter.
    case StartStep.BindInvalidChainReporter => bindInvalidChainReporter()
    // And the read side, for the same reason and with the same timing constraint: branch resolution must already know
    // to follow the CL's head before the first peer branch arrives. Also a no-op off a post-merge chain with a live
    // Engine API — see EngineApiBuilder.bindDesignatedHead.
    case StartStep.BindDesignatedHead => bindDesignatedHead()
    // the consensus layer's branch the import path does not adopt goes to the fork choice's recovery (B-297)
    case StartStep.BindBranchHandOff       => bindBranchHandOff()
    case StartStep.WarnOnExposedNamespaces => warnOnExposedNamespaces()
    // The Engine API (8551) and ETH JSON-RPC (8545) both bind in phase 3, each awaited, and whichever port the
    // supervisor probes for readiness binds LAST, so that "that port accepts a connection" implies the other one already
    // does (StartPlan orders the two by StdNode.engineApiBindsLast). The history matters because this ordering was
    // flipped twice, each flip fixing one hive simulator and breaking another:
    //   * 8545 probed, 8551 bound after it: the sim's engine_newPayloadV3 hit 8551 before it had bound (2026-06-01);
    //   * 8551 bound first, 8545 fire-and-forget: the harness's first eth_getBlockByNumber raced the 8545 bind;
    //   * 8551 then 8545, both awaited: correct for every simulator that probes 8545, wrong for `ethereum/sync`,
    //     whose sink node is probed on 8551 (hive sync.go:97). hive/fukuii/Dockerfile's HIVE_CHECK_LIVE_PORT was
    //     believed to pin the probe to 8545; it does not — libhive reads the port from the simulator's per-client
    //     parameters only (internal/libhive/api.go), defaulting to 8545.
    // The Engine API server is a no-op when the Engine API is disabled (e.g. ETC mainnet).
    case StartStep.StartJsonRpcHttpServer => startJsonRpcHttpServer()
    case StartStep.StartEngineApiServer   => startEngineApiServer()
    case StartStep.StartJsonRpcWsServer   => startJsonRpcWsServer()
    case StartStep.StartJsonRpcIpcServer  => startJsonRpcIpcServer()
    // Phase 5: background work
    case StartStep.StartSyncController => startSyncController()
    // a fence taken while the node starts (the admin listener is up from phase 1) defers them as a fenced start does
    // (S5b-4 review, forge W1); one taken while they start is caught after them, and stops them as the fence's step 1
    case StartStep.StartMining | StartStep.StartStratumJobs if fenceSignal.isFenced =>
      log.warn(s"The node was fenced while it started: $step is left for the first unfence")
      execute(StdNode.deferredWhileFenced(step))
    case StartStep.StartMining =>
      startMining()
      quiesceIfFencedMeanwhile("the mining protocol")
    case StartStep.StartStratumJobs =>
      startStratumJobs()
      quiesceIfFencedMeanwhile("the stratum JobManager")
    // A fenced start (spec 023 T065): the fence first; the Engine API's objects made on this thread (TL3), its listener
    // bound by the first unfence; the miner and stratum started by it, their metrics objects made here (TL3)
    case StartStep.EnterFence => enterFence()
    case StartStep.InitialiseEngineApi =>
      engineApiListener.foreach { _ =>
        StdNode.initialiseEngineApiObjects()
        log.warn("Engine API not bound: the node starts fenced, and the first unfence binds it")
      }
    case StartStep.DeferMining =>
      mining.ifEthash { _ =>
        val _ = PoWMiningMetrics
      }(())
      fenceSteps.defer("the mining protocol", () => startMining())
    case StartStep.DeferStratumJobs =>
      stratumJobsConfig.toOption.flatten.foreach(_ => com.chipprbots.ethereum.stratum.StratumMetrics: Unit)
      val progress = new StdNode.StratumStartProgress
      fenceSteps.defer("the stratum JobManager", () => startStratumJobs(progress))
    // Phase 6: non-critical maintenance
    case StartStep.RunDBConsistencyCheck           => runDBConsistencyCheck()
    case StartStep.StartPeriodicDBConsistencyCheck => startPeriodicDBConsistencyCheck()
    case StartStep.StartTuiUpdater                 => startTuiUpdater()
    case StartStep.TuiStarted(phase)               => tuiStarted(phase)

  /** The Storage view's reader (spec 029 FR-043), on a node whose database is RocksDB; none on any other.
    *
    * The properties are read without waiting (`RocksDbDataSource.properties`). The markers are point reads of the node
    * state store, which on their own would queue behind a writer for as long as a compaction runs: they are made inside
    * the same hold of the database as the properties (`whileFree`), where they wait for nothing, and no more than every
    * half minute. None of them writes; `forceAuditPassOnce` and the like are not among them. The audit is asked what it
    * has got to, and waited for a quarter of a second on the probe's thread; one that stopped by itself has withdrawn
    * its reference, so nothing is asked of it.
    */
  private def tuiStorageReader(): () => Option[StorageSample] =
    WriteBackDataSource.rocksDb(storagesInstance.dataSource) match
      case Some(rocks) =>
        val appState = storagesInstance.storages.appStateStorage
        // Each in words that say what the marker is and what its absence costs, and no more (vault): none says the
        // state is whole, and a marker that only a SNAP sync stamps is not a fault on a node that never ran one.
        def markers(): Vector[(String, String)] =
          val pivot = appState.getSnapSyncPivotBlock()
          val snapDone = appState.isSnapSyncDone()
          val snapState = snapDone || pivot.isDefined
          Vector(
            "State layout" -> appState.getStateLayout().fold("hash layout (default)")(v => s"unified path layout ($v)"),
            "SNAP sync" -> ((snapDone, pivot) match
              case (true, Some(n))  => s"done (SNAP, pivot $n)"
              case (true, None)     => "done (checkpoint import)"
              case (false, Some(n)) => s"not finished (SNAP state present, pivot $n)"
              case (false, None)    => "not run (no SNAP state on this datadir)"
            ),
            "Heal invariant" -> (
              if appState.hasSnapHealInvariant() then "marked (SNAP walk: what is present has its subtree)"
              else if snapState then "not marked (SNAP state present; a repair pass is owed)"
              else "not marked (a SNAP start stamps it; none has run)"
            ),
            "Checkpoint import" -> appState
              .getCheckpointImportInProgress()
              .fold("none")(what => s"running or interrupted ($what)"),
            "Code scan" -> appState.getSnapCodeScanOwed().fold("not owed")(why => s"owed: $why"),
            "Audit pass" -> (
              if appState.isSnapAuditOwed() then "a pass is owed"
              else
                appState.getSnapAuditCleanAnchor() match
                  case Some(AppStateStorage.AuditNoPivot) => "clean (checkpoint, no pivot)"
                  case Some(anchor)                       => s"clean at pivot $anchor"
                  case None => "none recorded (none owed until SNAP or a checkpoint finishes)"
            ),
            "Chain weights" -> (
              if appState.hasChainWeightInvariant() then "marked (every weight follows from its parent)"
              else "not marked: one reconcile pass owed"
            )
          )
        def audit(): AuditReading =
          import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
          given org.apache.pekko.util.Timeout = org.apache.pekko.util.Timeout(250.millis)
          given org.apache.pekko.actor.typed.Scheduler = system.scheduler
          BackgroundAudit.statusRef.fold(AuditReading.NotRunning) { ref =>
            Try(Await.result(ref.ask[BackgroundAudit.Status](BackgroundAudit.GetStatus(_)), 250.millis)) match
              case Success(status) =>
                AuditReading.Running(
                  AuditSample(
                    pass = status.pass,
                    nodes = status.counters.nodes,
                    accounts = status.counters.accounts,
                    holes = status.counters.holes,
                    repaired = status.counters.repaired,
                    unresolved = status.counters.unresolved,
                    paused = status.paused,
                    waitingForNextPass = status.waitingForNextPass,
                    elapsed = java.time.Duration.ofMillis(status.counters.elapsedMillis)
                  )
                )
              case Failure(_) => AuditReading.NoAnswer
          }
        TuiStatusProbe.LocalSources.storageReader(
          StorageSources(
            // One hold of the database for both: the markers' point reads never queue behind a writer.
            read = (withEstimates, withMarkers) =>
              rocks
                .whileFree(rocks.properties(withEstimates).map(StorageRead(_, Option.when(withMarkers)(markers()))))
                .flatten,
            storeName = StorageReader.storeName,
            audit = audit
          )
        )
      case _ => () => None

  /** The pool's transaction with `hash`, for the TUI's explorer: one ask of the pending transactions manager, waited
    * for at most a second on the caller's thread (the TUI's lookup worker, never the frame loop).
    */
  private def pendingFromPool(hash: ByteString): Option[ChainLookups.Pending] =
    import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
    given org.apache.pekko.util.Timeout = org.apache.pekko.util.Timeout(1.second)
    given org.apache.pekko.actor.typed.Scheduler = system.scheduler
    val asked = pendingTransactionsManagerTyped.ask[PendingTransactionsManager.PendingTransactionsResponse](
      PendingTransactionsManager.GetPendingTransactionsReq(_)
    )
    // A pool that does not answer is not a pool without the transaction: the lookup fails with the reason, and the
    // explorer shows it.
    val pool =
      try Await.result(asked, 1.second)
      catch
        case _: java.util.concurrent.TimeoutException =>
          throw new IllegalStateException("the transaction is not in a block, and the pool did not answer within 1 s")
    pool.pendingTransactions
      .find(_.stx.tx.hash.value == hash)
      .map(p => ChainLookups.Pending(p.stx.tx, p.stx.senderAddress, p.addTimestamp, p.receivedFromLocalSource))

  /** Tells the TUI, if there is one, that `phase` of the start has completed: its splash marks the phase done (spec 029
    * FR-020). Display only; it changes nothing the node does, and a node without `--tui` has no TUI to tell.
    */
  private def tuiStarted(phase: StartupPhase): Unit = Tui.current.foreach(_.startupDone(phase))

  private def startMetricsClient(): Unit =
    // The dashboard's in-process counters are made here, at start-up and outside any IO, so that no request is the
    // first to touch them (B-194: an initialiser that fails on a request's path is fatal to every IO runtime).
    // Making them reads no configuration and registers nothing.
    val _ = (
      com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node,
      com.chipprbots.ethereum.consensus.engine.EngineCallLog.Node,
      TxPoolMetrics.Node
    )
    val metricsConfig = MetricsConfig(instanceConfig.config)
    Metrics.configure(metricsConfig) match
      case Success(_) =>
        log.info("Metrics started")
        // Recorded into on the JSON-RPC path (an admission, a forwarded transaction), so made here (TL3)
        val _ = com.chipprbots.ethereum.transactions.TxIngressMetrics
        if metricsConfig.enabled && metricsConfig.tlsEnabled then startMetricsTlsServer(metricsConfig)

        if metricsConfig.enabled then
          // Always present: derived from the chain where the profile is silent (spec 024 DC-5).
          val snapSyncEnabled = instanceConfig.config.getBoolean("sync.do-snap-sync")

          if snapSyncEnabled then
            // Ensure app_snapsync_* series exist even before SNAP sync starts.
            val _ = SNAPSyncMetrics

          // Register the RocksDB block-cache hit/miss poll gauges against the live state DataSource
          // (spec 002 US2 / FR-005). No-op unless the DataSource is a RocksDbDataSource; the gauges
          // read 0.0 until db.rocksdb.enable-statistics = true.
          RocksDbCacheMetrics.register(storagesInstance.dataSource)

          // The state layout's meters (B-425): made when the storages were built, before this registry was installed;
          // they are on it from here, so db.state.* is exported from the start.
          com.chipprbots.ethereum.db.storage.pathstate.StateMetrics.register()

          // What the pool holds and is sent of blobs (B-1319): only on a chain with blob transactions.
          if blockchainConfig.forkTimestamps.cancunTimestamp.isDefined then
            com.chipprbots.ethereum.transactions.BlobMetrics.Node.register(Metrics.get())
      case Failure(exception) => throw exception

  /** The metrics endpoint over TLS (spec 030 FR-016): bound through the node's TLS stack and awaited; a bind that fails
    * stops the node, as for every TLS listener (FR-011).
    */
  private def startMetricsTlsServer(config: MetricsConfig): Unit =
    val bind = com.chipprbots.ethereum.tls.TlsServerEngine
      .metrics(instanceConfig.config, secureRandom)
      .left
      .map(e => new IllegalStateException(e.message))
      .flatMap(_.toRight(new IllegalStateException("fukuii.metrics.tls: TLS is not configured on this listener")))
      .fold(
        scala.concurrent.Future.failed,
        ctx =>
          tlsReloader.register(com.chipprbots.ethereum.tls.ListenerId.Metrics.label, ctx)
          com.chipprbots.ethereum.metrics.MetricsTlsServer.bind(config.interface, config.port, ctx)(using classicSystem)
      )
    try
      val binding = scala.concurrent.Await.result(bind, 10.seconds)
      log.info(s"Metrics server (TLS) bound to ${binding.localAddress}")
    catch
      case scala.util.control.NonFatal(e) =>
        throw StdNode.startupRefusal(
          s"Refusing to start: the metrics endpoint cannot start on ${config.interface}:${config.port} " +
            s"(${e.getClass.getSimpleName}: ${e.getMessage}). Fix fukuii.metrics (interface, port, tls), or set " +
            "fukuii.metrics.enabled = false."
        )

  private def loadGenesisData(): Unit =
    if !Config.testmode then genesisDataLoader.loadGenesisData()

  /** The datadir's chain record against the chain and schedule this start asks for (spec 024 DC-6). Off in test mode,
    * where the chain is the test's own and `testing_newChain` replaces it at will.
    */
  private def checkDatadirChainRecord(): Unit =
    if !Config.testmode then
      DatadirCompatibility.atStart(
        storagesInstance.storages.appStateStorage,
        blockchainReader,
        instanceConfig.blockchains.network,
        blockchainConfig
      ) match
        case Left(message) => throw StdNode.startupRefusal(message)
        case Right(Some(changed)) =>
          log.info(
            s"[DatadirChainRecord] fork schedule changed ahead of the head; recorded ${changed.renderedSchedule}"
          )
        case Right(None) => ()
      // spec 023 data-model §4: a datadir made for one role is not opened by a process of another
      DatadirCompatibility
        .roleAtStart(storagesInstance.storages.appStateStorage, instanceConfig.role)
        .swap
        .foreach(message => throw StdNode.startupRefusal(message))

  /** The record, written once the genesis is stored (spec 024 DC-6): a first start, or a datadir from before 024. */
  private def recordDatadirChain(): Unit =
    if !Config.testmode then
      DatadirCompatibility
        .recordIfAbsent(
          storagesInstance.storages.appStateStorage,
          blockchainReader,
          instanceConfig.blockchains.network,
          blockchainConfig
        )
        .foreach { r =>
          val best = storagesInstance.storages.appStateStorage.getBestBlockNumber()
          if best == 0 then log.info(s"[DatadirChainRecord] recorded chain '${r.chainKey}' for this datadir")
          else
            // a datadir from before spec 024: the schedule it was synced under is not known, so this start's is recorded
            log.warn(
              s"[DatadirChainRecord] recorded chain '${r.chainKey}' for this datadir (head $best) from this start's " +
                "fork schedule: a schedule an older release synced it under is not checked"
            )
        }
      // The role beside it (spec 023 data-model §4).
      if DatadirCompatibility.recordRoleIfAbsent(storagesInstance.storages.appStateStorage, instanceConfig.role) then
        log.info(s"[DatadirChainRecord] recorded role '${instanceConfig.role.key}' for this datadir")

  private def importChainData(): Unit =
    val chainFile = scala.util.Try(instanceConfig.config.getString("import-chain-file")).toOption
    chainFile.foreach { path =>
      log.info(s"Importing chain data from: $path")
      val summary = chainImporter.importChainFile(path)
      summary.busy match
        // another writer held the head: the import stopped there, nothing of that block written (B-487)
        case Some(busy) =>
          log.warn(
            s"[STATE-BUSY] Chain import: ${summary.imported} imported, ${summary.skipped} skipped, " +
              s"${summary.failed} failed, then stopped: ${busy.getMessage}. Restart to import the rest"
          )
        case None =>
          log.info(s"Chain import: ${summary.imported} imported, ${summary.skipped} skipped, ${summary.failed} failed")
    }

  private def runDBConsistencyCheck(): Unit =
    val appState = storagesInstance.storages.appStateStorage
    // Skip conditions live in StorageConsistencyChecker.applicability (shared with PeriodicConsistencyCheck):
    // - after SNAP sync: block headers 0..pivot don't exist yet; SNAP stores only the pivot header, earlier headers
    //   are downloaded incrementally during regular sync's block-by-block import.
    // - Bug 28, SNAP mid-sync: AppStateStorage.bestBlock holds the pivot number whose header we have, but the block
    //   body was never persisted and the 0..pivot chain is incomplete. The checker would log "Database seems to be in
    //   inconsistent state" and call shutdown, turning a recoverable mid-SNAP restart into an unrecoverable
    //   wipe-and-resync.
    // - Engine API mode: optimistic imports store blocks at the chain tip without the full header chain from genesis.
    StorageConsistencyChecker.applicability(appState, engineApiConfig.enabled) match
      case Some(StorageConsistencyChecker.SkipReason.SnapDone) =>
        log.info("Skipping DB consistency check: SNAP sync stores only pivot block header, not full header chain")
      case Some(StorageConsistencyChecker.SkipReason.SnapInProgress) =>
        log.info("Skipping DB consistency check: SNAP sync in progress (pivot header only, no full chain yet)")
      case Some(StorageConsistencyChecker.SkipReason.EngineApi) =>
        log.info("Skipping DB consistency check: Engine API mode uses optimistic block import")
      case None =>
        StorageConsistencyChecker.checkStorageConsistency(
          appState.getBestBlockNumber(),
          storagesInstance.storages.blockNumberMappingStorage,
          storagesInstance.storages.blockHeadersStorage,
          shutdown
        )(using log)

  private def startPeerManager(): Unit = peerManager ! PeerManagerActor.StartConnectingCmd

  /** With the node allowlist on, announces it (FR-060) and reloads its file every `reload-interval` (FR-058). */
  private def startAllowlistReload(): Unit =
    nodeAllowlistStore.foreach { store =>
      val interval = nodeAllowlistReloadInterval
      log.info(
        "P2P node allowlist on: {} node(s), {}, reload every {}; discovery is off",
        store.allowlist.snapshot.size,
        store.filePath.fold("no file (runtime edits refused)")(f => s"file $f"),
        interval
      )
      val _ = store.schedule(interval, classicSystem.scheduler)(using classicSystem.dispatcher)
      // metrics are configured by now: the meters go on the exported registry (see NodeAllowlistMetrics)
      com.chipprbots.ethereum.network.NodeAllowlistMetrics.register()
      // FR-051: the refusals, logged at DEBUG one by one, are summed at INFO each minute (contracts/observability.md)
      val _ = classicSystem.scheduler.scheduleWithFixedDelay(1.minute, 1.minute)(() =>
        com.chipprbots.ethereum.network.NodeAllowlistMetrics.summary().foreach(line => log.info(line))
      )(using classicSystem.dispatcher)
    }

  /** Load static peer nodes from ${datadir}/static-nodes.json and add each to the maintained-peers set.
    *
    * Besu reference: StaticNodesParser.fromPath() → DefaultP2PNetwork adds each to MaintainedPeers. Static peers are
    * maintained connections: the node will always attempt to reconnect on disconnect.
    */
  private def loadStaticNodes(): Unit =
    val datadir = instanceConfig.config.getString("datadir")
    val nodes = StaticNodesLoader.load(datadir)
    if nodes.nonEmpty then
      log.info("Loading {} static peer(s) from {}/{}", nodes.size, datadir, StaticNodesLoader.FileName)
      nodes.foreach { uri =>
        peerManager ! PeerManagerActor.AddMaintainedPeerCmd(uri, system.deadLetters)
        log.debug("Static peer added: {}", uri)
      }

  private def startServer(): Unit =
    // `txPoolConfig` is a lazy val read when the pool is first built, which no earlier step forces: read here, before
    // P2P binds, so that a refused value of `txPool.flood-control` (or `frame-evaluation`, `frame-signers`,
    // `frame-unpaid-builds`, B-878: one object) stops the start, not the first peer's transaction (B-873).
    val flood = txPoolConfig.floodControl
    val peerLimit = peerConfiguration.maxOutgoingPeers + peerConfiguration.maxIncomingPeers
    require(
      !flood.enabled || flood.maxTrackedPeers >= peerLimit,
      s"fukuii.txPool.flood-control.max-tracked-peers (${flood.maxTrackedPeers}) must be at least the peer limit " +
        s"($peerLimit = max-outgoing-peers + max-incoming-peers): a flooding peer would be forgotten by the others'"
    )
    server ! ServerActor.StartServer(
      networkConfig.Server.listenAddress,
      LocalEndpoints.resolve(networkConfig.Server.advertisedAddress.toList),
      networkConfig.Server.externalIpDetectionMode
    )

  /** The port an external supervisor probes to decide this node is ready, if one was configured
    * (`fukuii.network.readiness-port`; the hive adapter sets it from `HIVE_CHECK_LIVE_PORT`). `None` keeps the default
    * order, Engine API first and JSON-RPC last.
    */
  private lazy val readinessPort: Option[Int] =
    Try(instanceConfig.config.getInt("network.readiness-port")).toOption

  // On the unified state layout too since spec 018 C5a part 10: a SNAP sync hands its state off onto it, and the
  // overlay follows side branches and reorganisations from there.
  // the fork crossing observer (spec 036) first: it reads the head the node starts from, before the sync moves it
  private def startSyncController(): Unit =
    startForkCrossingObserver()
    startChainActivityObserver()
    syncController ! SyncController.WrappedSyncProtocol(SyncProtocol.Start)

  private def startMining(): Unit =
    // A node that produces blocks takes transactions from peers: core-geth's StartMining calls
    // `enableSyncedFeatures()` for the same reason, or a miner held behind the gate would mine empty blocks.
    if mining.config.generic.miningEnabled then txGossipGate.markSynced("block production is enabled")
    // The DAG gauges are written from the mining thread (EthashDAGManager), inside loops whose failure paths delete and
    // regenerate the DAG file, and eth_getWork / eth_submitWork / eth_mining touch the object on an IO fiber whether
    // or not this node mines. Initialise it here, after startMetricsClient and before that thread or the first request
    // exists, so that a failed initialiser surfaces at start-up and not on either (spec 027 slice 5, M2; B-194: a
    // LinkageError on an IO fiber is fatal to every IORuntime). Only under Ethash: no other mining touches it.
    mining.ifEthash { _ =>
      val _ = PoWMiningMetrics
    }(())
    mining.startProtocol(this)

  /** Spec 031 (B-771, B-772): the stratum block and the JobManager's keys are in range, and where they turn stratum on,
    * this node may run it: Ethereum Classic plain proof of work only (FR-013), with the plain proof-of-work block
    * generator. A node with stratum off is not looked at further: its mining is not built here.
    */
  private def checkStratumJobsAtStart(): Unit =
    val stratum = stratumConfig.fold(message => throw StdNode.startupRefusal(message), identity)
    com.chipprbots.ethereum.stratum.StratumConfig
      .poolApiRefusal(
        blockchainConfig.networkType,
        Seq(
          "network.rpc.http" -> jsonRpcConfig.httpApis,
          "network.rpc.ws" -> jsonRpcConfig.wsApis,
          "network.rpc.ipc" -> jsonRpcConfig.ipcApis
        ) ++
          // the TLS client-identity rules grant namespaces too (conduit L3); a rules file reloaded later is not
          // re-checked, and its pool there answers -32052, since stratum cannot run on this chain
          // a rules file that does not parse is refused by checkTlsAtStart; here it is said, not passed over
          com.chipprbots.ethereum.tls.IdentityRules
            .parse(instanceConfig.config, availableApis)
            .fold[Seq[com.chipprbots.ethereum.tls.IdentityRule]](
              { e =>
                log.warn(s"The pool namespace check could not read the client-identity rules: ${e.message}")
                Nil
              },
              _.rules
            )
            .map(rule => s"the client-identity rule ${rule.name}" -> rule.apis)
      )
      .foreach(message => throw StdNode.startupRefusal(s"Refusing to start: $message"))
    if stratum.enabled then
      com.chipprbots.ethereum.stratum.StratumConfig
        .chainRefusal(blockchainConfig.networkType, miningConfig.protocol)
        .foreach(message => throw StdNode.startupRefusal(message))
    // FR-068: a managed-miners list off ETC refuses the start whether or not stratum is enabled, as ConfigValidator does
    com.chipprbots.ethereum.stratum.StratumConfig
      .managedMinersRefusal(blockchainConfig.networkType, stratum.managedMiners)
      .foreach(message => throw StdNode.startupRefusal(message))
    stratumJobsConfig match
      case Left(message) => throw StdNode.startupRefusal(message)
      case Right(None)   => ()
      case Right(Some(_)) =>
        stratumJobsRunnable.left.foreach(message => throw StdNode.startupRefusal(message))

  /** Spec 031: the stratum JobManager, and with `enabled = true` the stratum server on it (S3, B-772). With stratum off
    * the JobManager runs only for the S2 measurement (`internal.measure-coinbases`), and no listener binds. The metrics
    * object is made first, off any IO path (TL3), and only then, so a node without stratum exposes none of it. A
    * listener that cannot bind refuses the start.
    */
  private def startStratumJobs(progress: StdNode.StratumStartProgress = new StdNode.StratumStartProgress): Unit =
    stratumConfig.toOption
      .filter(c => !c.enabled && c.managedMiners.nonEmpty)
      .foreach(_ =>
        log.warn(
          "fukuii.mining.stratum.managed-miners is ignored: the managed miners are polled only while stratum is " +
            "enabled (fukuii.mining.stratum.enabled = true)"
        )
      )
    stratumJobsConfig.toOption.flatten.foreach { config =>
      val _ = com.chipprbots.ethereum.stratum.StratumMetrics
      // each part once, so that the unfence's retry of a deferred start goes on from the part that failed (forge W2)
      val jobs = progress.jobs.get().getOrElse {
        spawnStratumJobManager(config) match
          case Left(message) => throw StdNode.startupRefusal(message)
          case Right(jobs) =>
            progress.jobs.set(Some(jobs))
            log.info(
              "Stratum JobManager started (spec 031): build parallelism {}, at most {} solo coinbases a block, " +
                "{} synthetic coinbases measured",
              config.buildParallelism,
              config.maxCoinbases,
              config.measureCoinbases
            )
            jobs
      }
      stratumConfig.toOption.filter(_.enabled).foreach { stratum =>
        // S7: the event outbox opens before the listeners bind, so the first session's events have a home
        if !progress.eventsOpen.get() then
          openStratumEvents(stratum).left.foreach(message => throw StdNode.startupRefusal(message))
          progress.eventsOpen.set(true)
        if !stratumServerRunning then
          try
            val bound = if stratumServerStarted then restartStratumServer() else startStratumServer(stratum, jobs)
            Await.result(bound, 10.seconds): Unit
          catch
            case scala.util.control.NonFatal(e) =>
              // not left recorded as running: a retry binds it again
              scala.util.Try(stopStratumServer(MiningQuiesceBuilder.StratumStopWait))
              throw StdNode.startupRefusal(
                s"Refusing to start: the stratum server cannot start (${e.getClass.getSimpleName}: " +
                  s"${e.getMessage}). Fix fukuii.mining.stratum.listeners, or set fukuii.mining.stratum.enabled = false."
              )
        // S8c (FR-068): the operator's managed miners, polled on threads of their own
        if progress.minersStarted.compareAndSet(false, true) then stratumMiners.foreach(_.start())
      }
    }

  /** The fork banner's settings (spec 036), read before anything binds: a bad one refuses the start in one line. */
  private def checkForkBannerAtStart(): Unit =
    try forkBannerConfig: Unit
    catch case e: Exception => throw StdNode.startupRefusal(s"fukuii.fork-banner: ${e.getMessage}")

  /** The pre-bind TLS pass: refuses the start on the first misconfiguration, logs one line per TLS listener. */
  private def checkTlsAtStart(): Unit =
    val config = instanceConfig.config
    TlsStartupCheck.run(config, availableApis) match
      case Left(message) => throw StdNode.startupRefusal(message)
      case Right(lines) =>
        if TlsStartupCheck.usesLegacy(config) then log.warn(TlsConfig.LegacyDeprecation)
        com.chipprbots.ethereum.tls.BindPolicy.insecureWarnings(config).foreach(line => log.warn(line))
        lines.flatMap(_.renderAll).foreach(line => log.info(line))

  private def startDiscoveryManager(): Unit = peerDiscoveryManagerTyped ! PeerDiscoveryManager.Start

  /** Starts the admin server and BLOCKS until the socket is listening, as [[startJsonRpcHttpServer]] does; none when
    * `fukuii.admin.enabled = false`. A bind failure refuses the start: an orchestrator that cannot probe the node could
    * not tell it is up.
    *
    * [[FleetMetrics]] is initialised here, on the start thread (protocol TL3: a metrics object's initialiser must not
    * run on an IO fiber, where a failure is fatal to every IORuntime), after the metrics client and before the first
    * request.
    */
  private def startAdminServer(): Unit =
    adminHttpServer.foreach { server =>
      FleetMetrics.register(instanceConfig.role.key, instanceConfig.chainKey)
      adminServerStarted = Some(server)
      StdNode.awaitAdminBind(server.run(), adminConfig.interface, adminConfig.port, 10.seconds) match
        case Right(binding) => log.info(s"Admin server bound to ${binding.localAddress}")
        case Left(message)  =>
          // its ActorSystem is closed here, not left to a stop the refused start may never run
          adminServerStarted = None
          scala.util.Try(Await.ready(server.stop(), StdNode.QuickStepBudget))
          throw StdNode.startupRefusal(message)
    }

  /** Starts the JSON-RPC HTTP server and BLOCKS until the socket is listening.
    *
    * `run()` only requests the bind -- it attaches a logging callback to the binding future and returns immediately --
    * so without this await the method returns while the port is still coming up. That made "node started" mean nothing
    * for 8545, and it is the whole of hive's `ethereum/sync` flakiness: startEngineApiServer() below awaits its own
    * binding, so 8551 is guaranteed listening on return while 8545 lands some unpredictable moment later. With
    * readiness gated on 8551 the harness declared the node ready at the earliest possible instant and its first
    * eth_getBlockByNumber raced the async 8545 bind -- "connection refused", instant fail, no retry, intermittent by
    * construction.
    *
    * Awaiting here makes 8545 genuinely the last port up, which is what hive/fukuii/Dockerfile's HIVE_CHECK_LIVE_PORT
    * now keys on: 8545 accepting connections implies 8551 already does.
    *
    * A bind failure, and an HTTPS server whose TLS context cannot be built, are fatal (B-148, spec 030 FR-011): a node
    * that logged it and ran on would look healthy with no RPC, or with the operator believing the port is encrypted.
    */
  private def startJsonRpcHttpServer(): Unit =
    val httpConfig = jsonRpcConfig.httpServerConfig
    maybeJsonRpcHttpServer match
      case Right(jsonRpcServer) if httpConfig.enabled =>
        StdNode.awaitJsonRpcHttpBind(jsonRpcServer.run(), httpConfig.interface, httpConfig.port, 10.seconds) match
          case Right(binding) => log.info(s"JSON-RPC HTTP server bound to ${binding.localAddress}")
          case Left(message)  =>
            // No server is listening: the dashboard's RPC view says so (spec 029 FR-039), then the start is refused.
            com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node
              .listening(com.chipprbots.ethereum.jsonrpc.RpcCallStats.Http, isListening = false)
            throw StdNode.startupRefusal(message)
      case Left(error) if httpConfig.enabled =>
        com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node
          .listening(com.chipprbots.ethereum.jsonrpc.RpcCallStats.Http, isListening = false)
        throw StdNode.startupRefusal(s"Refusing to start: $error (fukuii.network.rpc.http.mode must be http or https)")
      case _ => // Nothing
  /** The JSON-RPC transports as the dashboard's RPC view lists them (spec 029 FR-039): from the node's configuration,
    * with each one's exposure worked out once by the start-up warning's own rule. The Engine API is listed where it is
    * on, or where the chain is one it serves.
    */
  private def tuiRpcTransports: Seq[com.chipprbots.ethereum.console.TransportStatus] =
    import com.chipprbots.ethereum.console.TransportAuth
    import com.chipprbots.ethereum.console.TransportClientAuth
    import scala.util.chaining.scalaUtilChainingOps
    import com.chipprbots.ethereum.console.TransportKind
    import com.chipprbots.ethereum.console.TransportStatus
    val http = jsonRpcConfig.httpServerConfig
    val ws = jsonRpcConfig.wsServerConfig
    val ipc = jsonRpcConfig.ipcServerConfig
    def exposed(name: String, key: String, enabled: Boolean, interface: String, apis: Seq[String]): Seq[String] =
      RpcExposureCheck.exposedNamespaces(RpcExposureCheck.Transport(name, key, enabled, interface, apis))
    // each listener's TLS, client-auth and plaintext opt-out, as the bind policy reads them (spec 030 FR-061)
    val listeners = com.chipprbots.ethereum.tls.BindPolicy.listeners(instanceConfig.config).map(l => l.id -> l).toMap
    def tlsOf(id: com.chipprbots.ethereum.tls.ListenerId): TransportStatus => TransportStatus = t =>
      listeners.get(id).fold(t) { l =>
        val key = s"${l.key}.tls.client-auth"
        val auth =
          if !l.tls || !instanceConfig.config.hasPath(key) then TransportClientAuth.None
          else
            instanceConfig.config.getString(key).trim.toLowerCase(java.util.Locale.ROOT) match
              case "need" => TransportClientAuth.Need
              case "want" => TransportClientAuth.Want
              case _      => TransportClientAuth.None
        t.copy(tls = l.tls, clientAuth = auth, insecureBind = l.allowInsecure)
      }
    import com.chipprbots.ethereum.tls.ListenerId
    val engine = Option
      .when(engineApiConfig.enabled || blockchainConfig.networkType == NetworkType.ETH)(
        TransportStatus(
          TransportKind.Engine,
          engineApiConfig.enabled,
          None,
          s"${engineApiConfig.interface}:${engineApiConfig.port}",
          Seq("engine", "eth", "net", "web3"),
          TransportAuth.Jwt
        )
      )
      .map(tlsOf(ListenerId.EngineApi))
    Seq(
      TransportStatus(
        TransportKind.Http,
        http.enabled,
        None,
        s"${http.interface}:${http.port}",
        jsonRpcConfig.httpApis,
        TransportAuth.None,
        exposed("HTTP", "http", http.enabled, http.interface, jsonRpcConfig.httpApis)
      ).pipe(tlsOf(ListenerId.RpcHttp)),
      TransportStatus(
        TransportKind.Ws,
        ws.enabled,
        None,
        s"${ws.interface}:${ws.port}",
        jsonRpcConfig.wsApis,
        TransportAuth.None,
        exposed("WebSocket", "ws", ws.enabled, ws.interface, jsonRpcConfig.wsApis)
      ).pipe(tlsOf(ListenerId.RpcWs)),
      TransportStatus(
        TransportKind.Ipc,
        ipc.enabled,
        None,
        ipc.socketFile,
        jsonRpcConfig.ipcApis,
        TransportAuth.SocketFile
      )
    ) ++ engine

  /** The least time between two HTTP requests from one address, where the rate is limited. */
  private def tuiRateLimit: Option[java.time.Duration] =
    val limit = jsonRpcConfig.httpServerConfig.rateLimit
    Option.when(limit.enabled)(java.time.Duration.ofMillis(limit.minRequestInterval.toMillis))

  /** Logs a warning for each HTTP or WebSocket endpoint that serves personal, debug, admin, qa or miner while bound to
    * an address that is not loopback. IPC is not checked: its socket is protected by file permissions.
    */
  private def warnOnExposedNamespaces(): Unit =
    val http = jsonRpcConfig.httpServerConfig
    val ws = jsonRpcConfig.wsServerConfig
    val transports = Seq(
      RpcExposureCheck.Transport("HTTP", "http", http.enabled, http.interface, jsonRpcConfig.httpApis),
      RpcExposureCheck.Transport("WebSocket", "ws", ws.enabled, ws.interface, jsonRpcConfig.wsApis)
    )
    RpcExposureCheck.warnings(transports).foreach(warning => log.warn(warning))
    // B-896: the MCP miner writes, said at every start they are on, and warned where `mcp` reaches other hosts
    val mcpExposed = transports.filter(t => RpcExposureCheck.exposedNamespaces(t).contains("mcp")).map(_.name)
    com.chipprbots.ethereum.jsonrpc.mcp.McpStratum
      .writesNotices(com.chipprbots.ethereum.jsonrpc.mcp.McpStratum.minerWritesOf(instanceConfig.config), mcpExposed)
      .foreach(_.fold(warning => log.warn(warning), line => log.info(line)))

  /** Starts the WebSocket server. Over TLS it waits for the bind, and a bind that fails stops the node (spec 030
    * FR-011): a node that ran on would leave the operator believing WSS is served. Plaintext keeps its asynchronous
    * start.
    */
  private def startJsonRpcWsServer(): Unit =
    val wsConfig = jsonRpcConfig.wsServerConfig
    if wsConfig.enabled && wsConfig.tlsEnabled then
      StdNode.awaitJsonRpcWsBind(jsonRpcWsServer.lifecycle.start(), wsConfig.interface, wsConfig.port, 10.seconds) match
        case Right(binding) => log.info(s"JSON-RPC WSS server bound to ${binding.localAddress}")
        case Left(message)  => throw StdNode.startupRefusal(message)
    else if wsConfig.enabled then jsonRpcWsServer.run()

  private def startJsonRpcIpcServer(): Unit =
    if jsonRpcConfig.ipcServerConfig.enabled then jsonRpcIpcServer.run()

  /** With the Engine API enabled the node needs a consensus client to follow a post-merge chain, so a port it cannot
    * bind is fatal: a node that logs it and runs on would look healthy and never sync.
    */
  private def startEngineApiServer(): Unit =
    engineApiListener.foreach { listener =>
      // engine_newPayload, engine_forkchoiceUpdated and the JWT check record into EngineApiMetrics on an IO fiber.
      // Initialise it here, after startMetricsClient and before the first request can arrive, so that a failed
      // initialiser surfaces at start-up (B-194: a LinkageError on an IO fiber is fatal to every IORuntime). The
      // listener's binds, this one included, run on an IO path (spec 023 S5b-3): every object a bind and a close touch
      // is initialised here, on the start-up thread, first (TL3).
      StdNode.initialiseEngineApiObjects()
      val bind = listener.bind().unsafeToFuture()(using IORuntime.global)
      StdNode.awaitEngineApiBind(bind, engineApiConfig.interface, engineApiConfig.port, 10.seconds) match
        case Right(binding) => log.info(s"Engine API server bound to ${binding.localAddress}")
        case Left(message)  =>
          // a bind that failed tore its server down; one still binding is closed here, and nothing binds after, not
          // left to a stop the refused start may never run
          adminServerStarted = None
          scala.util.Try(listener.shutdown(StdNode.QuickStepBudget).unsafeRunSync()(using IORuntime.global))
          throw StdNode.startupRefusal(message)
    }

  def startPeriodicDBConsistencyCheck(): Unit =
    if Config.Db.periodicConsistencyCheck then
      periodicConsistencyCheckSystem = Some(
        ActorSystem(
          Behaviors
            .supervise(
              PeriodicConsistencyCheck.start(
                storagesInstance.storages.appStateStorage,
                storagesInstance.storages.blockNumberMappingStorage,
                storagesInstance.storages.blockHeadersStorage,
                shutdown,
                engineApiConfig.enabled
              )
            )
            .onFailure[Throwable](SupervisorStrategy.restart.withLimit(3, 1.minute)),
          "PeriodicDBConsistencyCheck"
        )
      )

  /** The TUI's frame loop, before anything else starts: the splash is a view of it (spec 027 FR-013). */
  private def startTuiFrames(): Unit =
    // Tui.current, never getInstance(): a node started without --tui has no TUI, and asking must not make one (B-045).
    Tui.current.filter(_.isEnabled).foreach { tui =>
      // `q` restores the terminal, runs this node's stop (or waits for one under way), then exits with its status
      // (B-452): the JVM's hook does not wait for a stop under way, so exiting first could cut the database's close.
      val quit = StdNode.tuiQuit(tui, () => stopForExit(), code => sys.exit(code))
      // The settings Fukuii.main loaded (`fukuii.tui` plus the environment) when it built the TUI.
      val updater = TuiUpdater(tui, tui.config, () => tuiSnapshots.get, Config.blockchains.network, quit)
      // The chain's identity, from the configuration alone, before the first frame: the sidebar's icon and the header
      // name the network while the node is still starting. Display only: the fork configuration is read, never
      // changed (spec 027 FR-017).
      tui.updateChain(ChainFacts.from(blockchainConfig, BuildInfo.version))
      tuiUpdater = Some(updater)
      updater.start()
    }

  /** The TUI's status poll, on its own thread, once the actors it asks exist (spec 027 FR-011). */
  private def startTuiUpdater(): Unit =
    Tui.current.filter(_.isEnabled).foreach { tui =>
      log.info("Starting TUI status probe")
      val settings = tuiNodeSettings()
      tui.updateNodeSettings(settings)
      // Spec 027 slice 5. The consensus-layer panel exists on a post-merge chain with a live Engine API, the gate that
      // binds the designated head (`bindDesignatedHead`): an ETC node, even one with an Engine API for `testing_*`, has
      // none and no engine series. The mining panel exists on ETC. Each reading is a thunk the probe thread calls: the
      // fork choice through one read of the manager's state (the manager itself is not handed to the TUI, whose
      // listener slot is the SNAP pivot's feed), the safe and finalized numbers by header lookup, and the coinbase
      // from the same provider `eth_coinbase` and `eth_getWork` answer from.
      val consensusLayerPanel = engineApiConfig.enabled && blockchainConfig.terminalTotalDifficulty.isDefined
      val local = TuiStatusProbe.LocalSources.node(
        dataDir = Option(settings.dataDir).filter(_.nonEmpty).map(new java.io.File(_)),
        // Only ETH's fork timeline stands on a timestamp; ETC's stands on the block number, so no header is read.
        headTimestamp =
          if blockchainConfig.networkType == NetworkType.ETH then
            () => blockchainReader.getBestBlockHeader.map(_.unixTimestamp.toLong)
          else () => None,
        cl =
          if consensusLayerPanel then
            TuiStatusProbe.LocalSources.clReader(
              forkChoice = () =>
                forkChoiceManager.getState
                  .map(s => ForkChoiceHashes(s.headBlockHash, s.safeBlockHash, s.finalizedBlockHash)),
              headerNumber = hash => blockchainReader.getBlockHeaderByHash(BlockHash(hash)).map(_.number.toLong)
            )
          else () => None,
        mining =
          if blockchainConfig.networkType == NetworkType.ETC then
            TuiStatusProbe.LocalSources.miningReader(coinbase = () => coinbaseProvider.get().toString)
          else () => None,
        // Spec 029 slice 3: the head and its ancestors, read by hash on the probe's thread, a bounded number a poll.
        // The same lookups the JSON-RPC block methods make; display only.
        chain = Some(
          new ChainReads.Source(
            bestHeader = () => blockchainReader.getBestBlockHeader,
            headerByHash = blockchainReader.getBlockHeaderByHash,
            bodyByHash = blockchainReader.getBlockBodyByHash
          )
        ),
        // Spec 029 slice 4, the Mempool view. The fee is the oracle's, which `eth_maxPriorityFeePerGas` answers with
        // (a gas price on a chain with no base fee), cached by head. A transaction that left the pool is looked up in
        // the transaction index to tell mined from dropped. Display only.
        suggestedFee = () => Some(gasPriceOracle.suggestTipCap()),
        isMined = hash =>
          ChainReads
            .bytes(hash)
            .exists(b =>
              CanonicalTxLookup(storagesInstance.storages.transactionMappingStorage, blockchainReader, b).isDefined
            ),
        poolCapacity = txPoolConfig.txPoolSize,
        poolCounters = () => Some(TxPoolMetrics.Node.snapshot),
        // Spec 029 slice 5, the RPC view: the transports as configured, and what their servers counted.
        rpc = TuiStatusProbe.LocalSources.rpcReader(tuiRpcTransports, tuiRateLimit),
        // Spec 029 slice 6, the System and Storage views: this JVM's own beans and the RLPx byte counts; the
        // database's properties, read without waiting, and the node's markers. Display only: nothing is written.
        system = TuiStatusProbe.LocalSources.systemReader(),
        storage = tuiStorageReader(),
        // Spec 031 S8, the Mining view: the stratum service's own objects, on ETC with stratum enabled; its lists only
        // while the view is on screen.
        stratum = stratumPool
          .filter(_ => TuiView.miningOn(blockchainConfig.networkType))
          .fold(() => Option.empty[StratumSample])(pool =>
            new StratumReader(
              pool,
              () => tui.stratumWant,
              // S8c: the managed miners, as their own poller last found them
              miners = stratumMiners.fold(() => Vector.empty[MinerRow])(m => () => StratumReader.minerRows(m))
            )
          ),
        // Spec 036: the forks this node crossed live, for the fork event and the Chain view.
        forkCrossings = () => forkCrossingRecord.all,
        // The fork id the handshake tells a peer (EIP-2124, EIP-6122), computed the same way, for display.
        forkId = () =>
          blockchainReader.getBestBlockHeader.map { head =>
            val genesis = blockchainReader.genesisHeader
            val id = ForkId.create(genesis.hash.value, genesis.unixTimestamp.toLong, blockchainConfig)(
              head.number.value,
              head.unixTimestamp.toLong
            )
            f"0x${id.hash.toLong}%08x" + id.next.fold("")(next =>
              s", next ${ForkId.knownSentinels.getOrElse(next, next.toString)}"
            )
          }
      )
      // Spec 029 slice 7: the operator's actions, each tied to the node's own function that carries it out. They run
      // on threads of the dashboard's action runner.
      val (tuiActions, tuiActionsNotOffered) = TuiActions.of(this, tui.config.alerts)
      tui.setActions(tuiActions, tuiActionsNotOffered)
      // Spec 029 slice 3: the explorer's lookups, answered from the node's own stores on a worker thread of the TUI's.
      // The same reads the JSON-RPC block, transaction and account methods make; nothing is written.
      tui.setLookups(
        new ChainLookups(
          bestHeader = () => blockchainReader.getBestBlockHeader,
          headerByNumber = blockchainReader.getBlockHeaderByNumber,
          headerByHash = blockchainReader.getBlockHeaderByHash,
          bodyByHash = blockchainReader.getBlockBodyByHash,
          receiptsByHash = blockchainReader.getReceiptsByHash,
          txLocation = hash =>
            CanonicalTxLookup(storagesInstance.storages.transactionMappingStorage, blockchainReader, hash)
              .map(found => (found.block.header.hash.value, found.txIndex)),
          accountAt = blockchainReader.accountAt,
          codeSize = hash => storagesInstance.storages.evmCodeStorage.get(hash).map(_.size),
          sender = stx => SignedTransaction.getSender(stx)(using blockchainConfig),
          // A pending transaction opens too (FR-036): the pool is asked, on the lookup worker's thread, with a bound.
          pending = hash => pendingFromPool(hash)
        )
      )
      // The genesis block is loaded by now: its hash completes the chain's identity (spec 029 FR-027).
      tui.updateChain(
        ChainFacts
          .from(blockchainConfig, BuildInfo.version)
          .copy(genesisHash = Some(ChainReads.hex(blockchainReader.genesisHeader.hash.value)))
      )
      val probe = new TuiStatusProbe(
        peerManager,
        syncController,
        () => blockchainReader.getBestBlockNumber,
        peerConfiguration.maxOutgoingPeers + peerConfiguration.maxIncomingPeers,
        () => SNAPSyncMetrics.latestSample,
        local = local,
        // Spec 027 slice 4: each peer's client id and best block, and the txpool; asked in the same bounded wait.
        networkPeerManager = Some(networkPeerManager),
        txPool = Some(pendingTransactionsManagerTyped),
        // The whole pool is read only while the Mempool view is on screen (FR-037).
        poolWanted = () => tui.wantsPool
      )(using system.scheduler)
      // Polling ends with the TUI: after `d`, a lost terminal or a failed key read, nothing reads the snapshots.
      val thread = new TuiProbeThread(probe, tui.config.statusPollIntervalMs, tuiSnapshots, () => tui.isEnabled)
      tuiProbe = Some(thread)
      thread.start()
    }

  private def tuiNodeSettings(): NodeSettings =
    val c = instanceConfig.config
    def opt[A](f: => A): Option[A] = Try(f).toOption
    NodeSettings(
      dataDir = opt(c.getString("datadir")).getOrElse(""),
      network = Config.blockchains.network,
      syncMode = if syncConfig.doSnapSync then "SNAP" else "Full",
      pruningMode = storagesInstance.pruningMode.toString,
      maxPeers = peerConfiguration.maxOutgoingPeers + peerConfiguration.maxIncomingPeers,
      rpcEnabled = opt(c.getBoolean("network.rpc.http.enabled")).getOrElse(false),
      rpcPort = opt(c.getInt("network.rpc.http.port")).getOrElse(0),
      miningEnabled = opt(c.getBoolean("mining.mining-enabled")).getOrElse(false),
      wsEnabled = opt(c.getBoolean("network.rpc.ws.enabled")).getOrElse(false),
      wsPort = opt(c.getInt("network.rpc.ws.port")).getOrElse(0),
      ipcEnabled = opt(c.getBoolean("network.rpc.ipc.enabled")).getOrElse(false),
      engineEnabled = opt(c.getBoolean("network.engine-api.enabled")).getOrElse(false),
      enginePort = opt(c.getInt("network.engine-api.port")).getOrElse(0),
      forkEvent = forkBannerConfig.enabled && forkBannerConfig.tuiEvent
    )

  // The stop, run by the first call (B-274, B-426). A later call waits for it to end, so the SIGTERM handler that comes
  // after a stop began elsewhere (a failed start, `shutdownOnError`) exits with that stop's outcome, not while the
  // database still closes; one re-entered on the stop's own thread returns at once. The JVM hook does not wait: a start
  // that fails shuts the node down within a bound and then exits, and a first stop that overran its bound must not
  // hold that exit up (B-274). Lazy: the hook can run before this trait's constructor has.
  private lazy val stopOnce = new StopOnce[ShutdownSequence.Outcome](() => shutDownOnce())

  override def shutdown: () => Unit = () => stopOnce.run(): Unit

  override def shutdownOnExit(): Unit = stopOnce.runOrLeave()

  /** Whether this node's stop has run and closed the database: the exit status of a SIGTERM stop is 0 only then. */
  def stoppedCleanly: Boolean = stopOnce.outcome.exists(_.toOption.exists(_.completed(StdNode.CloseDatabase)))

  /** Runs this node's stop, or waits for the one under way, and says whether it closed the database: what an exit path
    * that starts once the node is up calls before it exits (SIGTERM, the TUI's `q`, the Ephemery reset; B-452).
    */
  def stopForExit(): Boolean =
    shutdown()
    stoppedCleanly

  /** The store failed during an import (B-440, the user's decision of 2026-11-24): a write refused, a read that failed,
    * or a store busy `ConsensusAdapter.BusyBeforeStop` times with no block made the head, and for at least
    * `ConsensusAdapter.BusyStopAfter`. The node stops, on a thread of its own, and exits non-zero
    * ([[StopSignal.stopThenExitAside]]).
    */
  override lazy val onFatalStoreFailure: Throwable => Unit =
    val stop =
      StopSignal.stopThenExitAside("the store failed", () => stopForExit(), code => sys.exit(code))
    _ => stop()

  /** The drain half of a stop: [[LifecycleController.drain]] within `bound`, from `Running` or `Draining`; from
    * `Stopping` (an admin stop) it waits for the same count, which is zero if that stop drained already. A drain that
    * ends in a timeout is logged, not thrown: the stop goes on with requests still in flight, as it always did.
    */
  private def drainBeforeStop(bound: FiniteDuration): Unit =
    import cats.effect.unsafe.IORuntime
    // From `Stopping` (an admin stop answered, and may still be waiting) the wait is not skipped: a SIGTERM in that
    // window would otherwise close the node under requests in flight. When the admin stop has drained already the
    // count is zero and the wait returns at once.
    val waited =
      if lifecycleController.state == LifecycleState.Stopping then lifecycleController.awaitDrained(bound)
      else lifecycleController.drain(bound).map(_.map(_ => ()))
    Try(waited.unsafeRunSync()(using IORuntime.global)).fold(
      e => log.warn("[SHUTDOWN] the drain failed; the stop goes on", e),
      {
        case Right(_) => log.info("[SHUTDOWN] drained: no request in flight")
        case Left(LifecycleError.Timeout) =>
          log.warn(
            s"[SHUTDOWN] the drain gave up after $bound with ${lifecycleController.inFlight} request(s) in flight"
          )
        case Left(other) => log.warn(s"[SHUTDOWN] the drain ended with $other")
      }
    )

  /** `POST /lifecycle/stop`, on the admin stop thread: waits for the requests in flight (at most `drainBound`; the
    * state is `Stopping`, so new ones are refused already), then the same stop as SIGTERM's, then exits the process
    * with the stop's status (0 when the database closed).
    */
  override protected def stopFromAdmin(drainBound: FiniteDuration): Unit =
    import cats.effect.unsafe.IORuntime
    // whatever the drain does, the stop runs: a throw here would leave the node `Stopping` (503, not ready) for good
    try
      lifecycleController.awaitDrained(drainBound).unsafeRunSync()(using IORuntime.global) match
        case Right(_) => log.info("[SHUTDOWN] drained: no request in flight")
        case Left(error) =>
          log.warn(
            s"[SHUTDOWN] the drain before the stop ended with $error; requests in flight: ${lifecycleController.inFlight}"
          )
    catch case scala.util.control.NonFatal(e) => log.warn("[SHUTDOWN] the drain before the stop failed; stopping", e)
    StopSignal.stopThenExit("admin stop", () => stopForExit(), code => sys.exit(code))

  private def shutDownOnce(): ShutdownSequence.Outcome =
    import ShutdownSequence.Budget
    import ShutdownSequence.Step
    val quick = Budget.Bounded(StdNode.QuickStepBudget)
    // A step that bounds its own wait by `shutdown-timeout` is given that much and a little more, so its own wait, not
    // the sequence's, is what ends it.
    val ownWait: Budget = Budget.upTo(shutdownTimeoutDuration + StdNode.OwnWaitMargin)
    val drainBound = StdNode.sigtermDrainBound(adminConfig.drainTimeout, shutdownTimeoutDuration)
    val steps = Seq(
      // New JSON-RPC work is refused (HTTP 503) and the requests in flight are waited for, at most `sigtermDrainBound`
      // (spec 023 T068). It is the first step: nothing is stopped while a request still uses it. No-op once a drain or a
      // stop through the admin API has already waited.
      Step("drain", Budget.Bounded(drainBound + StdNode.OwnWaitMargin), () => drainBeforeStop(drainBound)),
      // the admin surface reports `stopping` from here, and reads no more of the store than it already has (spec 023)
      Step("admin lifecycle", quick, () => lifecycleController.stop(): Unit),
      Step("TLS reloader", quick, () => tlsReloader.shutdown()),
      // the stratum listeners stop taking connections first (spec 031 S3); the sessions open end with the actor system
      // closed, so that a restore racing the shutdown (spec 023 S5b-2) never binds again
      Step("stratum server", quick, () => closeStratumServer(StdNode.QuickStepBudget)),
      // S8c: the managed miners' polling threads; Option(...).flatten as below (B-399)
      Step("stratum miners", quick, () => Option(stratumMiners).flatten.foreach(_.stop())),
      // Option(...).flatten: a start refused while a parent trait initialises runs this stop before BaseNode's
      // constructor has set these fields, so they are still null, not None (B-399).
      Step("TUI probe", quick, () => Option(tuiProbe).flatten.foreach(_.stop())),
      Step("TUI updater", quick, () => Option(tuiUpdater).flatten.foreach(_.stop())),
      Step("TUI", quick, () => Tui.current.foreach(_.shutdown())),
      // a role that never started discovery or the miner does not build them to stop them (spec 023 S3)
      Step(
        "discovery stop",
        quick,
        () => if roleProfile.bindsDiscovery then peerDiscoveryManagerTyped ! PeerDiscoveryManager.Stop
      ),
      Step("miner", quick, () => if roleProfile.mayMine then mining.stopProtocol()),
      // Stop the Engine API server first: it owns its own Http() binding (port 8551) on a dedicated ActorSystem +
      // IORuntime. Terminate them before the main ActorSystem so the port is released and its dispatcher/compute pools
      // don't outlive node death. It is also the one writer from outside: no newPayload executes a block after it.
      // Graceful (B-826): the requests in flight are answered and their handlers awaited within the bound; past it the
      // pools are torn down all the same and the timeout is this step's failure, reported, never swallowed. Nothing
      // binds after it (a rebind racing it fails).
      Step(
        "Engine API server",
        ownWait,
        () =>
          engineApiListener.foreach { listener =>
            val bound = shutdownTimeoutDuration match
              case fd: FiniteDuration => fd
              case _                  => EngineApiHttpServer.DefaultCloseDeadline
            listener.shutdown(bound).unsafeRunSync()(using IORuntime.global)
          }
      ),
      // The recovery of a state that is no longer held stops once nothing can ask for one, and before the data source
      // closes: one under way ends after the block it is executing (spec 018 C4d part 3).
      Step("state recovery", quick, () => stateRecovery.foreach(_.close())),
      // Discovery's own runtime goes once the Stop sent above has released the service (UDP socket, feeder), and before
      // the actor system that hosts PeerDiscoveryManager is terminated (task #52).
      Step(
        "discovery runtime",
        Budget.Bounded(StdNode.DiscoveryRuntimeWait + StdNode.OwnWaitMargin),
        () => shutdownDiscoveryIoRuntime(StdNode.DiscoveryRuntimeWait)
      ),
      // The secondary ActorSystem hosting the periodic DB consistency check.
      Step(
        "consistency-check actor system",
        Budget.upTo(shutdownTimeoutDuration),
        () =>
          Option(periodicConsistencyCheckSystem).flatten.foreach { s => // null before the constructor ran (B-399)
            s.terminate()
            Await.ready(s.whenTerminated, Duration.Inf): Unit
          }
      ),
      // Sync (SNAP and regular), the peers, the miner's coordinator, the JSON-RPC and WebSocket servers' streams: every
      // actor. It terminates once each actor has returned from the message it is handling, so past its budget the log
      // names the actors still alive and the calls their threads are in (B-426: 15 s passed and nothing said which).
      Step(
        "actor system",
        Budget.upTo(shutdownTimeoutDuration),
        () => Await.ready(system.classicSystem.terminate(), Duration.Inf): Unit,
        onOverrun = () =>
          val tree = Try(system.printTree).getOrElse("(no actor tree)")
          Some(
            s"actors still alive:\n$tree\n" +
              ShutdownSequence
                .busyThreadStacks(system.name)
                .fold("no busy thread of the actor system")(stacks => s"its busy threads:\n$stacks")
          )
      ),
      // B-1281: after the pool, which writes to it. What is not finished in time is only missing at the next start.
      Step(
        "blob pool store",
        quick,
        () =>
          blobPoolStore.foreach { store =>
            if !store.close(StdNode.QuickStepBudget / 2) then
              log.warn("[SHUTDOWN] not all pooled blob transactions were written for the next start")
          }
      ),
      // S7: after the stratum server, the miner and every actor (the sessions' session.closed events), before the
      // database: drains the outbox's pending events into its own store, then closes it
      Step("stratum events", Budget.upTo(shutdownTimeoutDuration), () => closeStratumEvents()),
      Step(
        "port forwarding",
        Budget.upTo(shutdownTimeoutDuration),
        () => Await.ready(stopPortForwarding(), Duration.Inf): Unit
      ),
      Step("IPC server", quick, () => if jsonRpcConfig.ipcServerConfig.enabled then jsonRpcIpcServer.close()),
      Step("metrics", quick, () => Metrics.get().close()),
      // Last, once nothing that writes is left running, and with no budget: a close cut short is the corruption a
      // clean stop is there to avoid. It waits for the block import under way, if any, to commit, and holds the import
      // lock while it closes, so no other block import starts; RocksDB's close then waits for the writes in progress and
      // cancels the running compactions (B-281).
      Step(
        StdNode.CloseDatabase,
        Budget.Unbounded(ShutdownSequence.DefaultNotice),
        () =>
          StdNode.closeAfterImports(
            StdNode.ImportWait,
            wait => close => com.chipprbots.ethereum.ledger.ChainInsertLock.tryExclusive(wait)(close()),
            () => storagesInstance.dataSource.close()
          )
      ),
      // The admin listener goes last, with an actor system of its own, so that a stopping process can be observed to the
      // end (spec 023 contracts/admin-api.md). It is not the database's close: a clean stop does not depend on it.
      Step(
        "admin server",
        quick,
        () =>
          Option(adminServerStarted).flatten.foreach(server =>
            Await.ready(server.stop(), StdNode.QuickStepBudget): Unit
          )
      )
    )
    ShutdownSequence.run(steps)

  /** `-Dfukuii.snap.clearDoneOnStart` on the unified state layout (spec 018 C5a part 10): refused, and the node does
    * not start. It re-runs SNAP's healing over a state the node holds, on the hash-keyed store, which this layout never
    * reads; a SNAP sync here never starts over a state. The validator does not see a system property, so it is here.
    */
  def refuseSnapRepairOnTheGuard(): Unit =
    com.chipprbots.ethereum.blockchain.sync.PathLiveSync
      .snapRepairRefusal(System.getProperty("fukuii.snap.clearDoneOnStart", "false").toBoolean)
      .foreach(why => throw new IllegalStateException(why))

  /** A datadir whose offline chain import has not finished (B-1145): refused, before any step of the start has written
    * to the database, unless the operator accepts it
    * ([[com.chipprbots.ethereum.blockchain.sync.PathLiveSync.unfinishedImportRefusal]]). The import command itself
    * never comes here: it starts nothing. The mark is only ever set on the unified layout.
    */
  def refuseAnUnfinishedImport(): Unit =
    import com.chipprbots.ethereum.blockchain.sync.PathLiveSync
    val appState = storagesInstance.storages.appStateStorage
    val accepted = com.chipprbots.ethereum.db.storage.pathstate
      .StateConfig(instanceConfig.config)
      .chainImport
      .acceptIncomplete
    PathLiveSync
      .unfinishedImportRefusal(appState, accepted)
      .foreach(why => throw StdNode.startupRefusal(s"Refusing to start: $why"))
    PathLiveSync
      .unfinishedImport(appState)
      .foreach(what => log.warn(s"Starting all the same (fukuii.state.import.accept-incomplete = true): $what"))

  /** A node on the unified state layout that would run regular sync with no state at all (spec 018 C5a part 10):
    * refused, and the node does not start
    * ([[com.chipprbots.ethereum.blockchain.sync.PathLiveSync.regularSyncWithNoStateRefusal]]). Regular sync from the
    * genesis state starts, on every chain (the user's decision of 2026-11-24, B-314).
    */
  def refuseRegularSyncWithNoStateOnTheGuard(): Unit =
    storagesInstance.storages.pathStateStorage.foreach { pathState =>
      val appState = storagesInstance.storages.appStateStorage
      com.chipprbots.ethereum.blockchain.sync.PathLiveSync
        .regularSyncWithNoStateRefusal(
          doSnapSync = syncConfig.doSnapSync,
          testMode = Config.testmode,
          anchor = pathState.anchor,
          syncStarted = appState.isSnapSyncDone() || appState.getSnapSyncPivotBlock().isDefined
        )
        .foreach(why => throw new IllegalStateException(why))
    }

  /** Finishes, at a start, a clear of the state for a sync from scratch that did not reach its end
    * ([[com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage.finishPendingClear]]).
    */
  def finishPendingStateClear(): Unit =
    storagesInstance.storages.pathStateStorage.foreach { pathState =>
      val genesis = blockchainReader.getBlockHeaderByNumber(0).map(_.hash.value)
      if pathState.finishPendingClear(genesis) then
        log.warn("[STATE-CLEAR] The state was being cleared for a sync from scratch when the node stopped: it is clear")
    }

  /** The operator's switch that ends the loop guard of the escalations (spec 018 C5a part 7b): at a start, before
    * anything syncs, since a clear writes the list back under locks this does not take.
    */
  def forgetGivenUpBranchesIfAsked(): Unit =
    val appState = storagesInstance.storages.appStateStorage
    com.chipprbots.ethereum.blockchain.sync.EscalationHandler.forgetGivenUpAtStart(
      com.chipprbots.ethereum.db.storage.pathstate.StateConfig(instanceConfig.config).recovery.forgetGivenUpBranches,
      () => appState.getStateEscalationGivenUp(),
      () => appState.forgetGivenUpBranches().commitSync(),
      log.warn(_),
      () => appState.getStateEscalationLast(),
      () => appState.forgetStateEscalationLast().commitSync()
    ): Unit

  /** The reconciliation at start of a datadir on the unified state layout ([[StateReconciliation]]): the best block and
    * the index of blocks by number made those of the block whose state the disk holds. It throws, and the node does not
    * start, on a datadir it cannot mend.
    */
  def reconcileState(): Unit =
    storagesInstance.storages.pathStateStorage.foreach { pathState =>
      StateReconciliation.run(
        storagesInstance.storages.appStateStorage,
        pathState,
        blockchainReader,
        blockchainWriter,
        testMode = Config.testmode
      ) match
        case StateReconciliation.Outcome.Consistent(anchor) =>
          log.info("State reconciled at start: the best block is the block whose state is held ({})", anchor.show)
        case other => log.info("State reconciliation at start: {}", other)
    }

  /** Restores the number->hash entry at the best block's height if an earlier version rewrote the best block's header
    * (SNAP startup) and left the index naming the forged copy. See [[BlockchainWriter.repairBestBlockNumberMapping]].
    */
  def repairBestBlockMapping(): Unit =
    blockchainWriter.repairBestBlockNumberMapping(blockchainReader) match
      case BestMappingRepair.Consistent => ()
      case BestMappingRepair.Restored(number, bestHash, wasMappedTo, removedOrphan) =>
        log.warn(
          "Repaired canonical index: block {} was mapped to {} (not the best block); restored mapping to best block {}. " +
            "Forged header removed: {}. Cause: an earlier version rewrote the best block's header after SNAP.",
          number,
          wasMappedTo.toHexString,
          bestHash.toHexString,
          removedOrphan
        )
      case BestMappingRepair.Refused(number, bestHash, mappedTo, headerPresent, bodyPresent, reason) =>
        log.error(
          "Canonical index inconsistent at block {}: mapped to {} but best-block info names {} " +
            "(best header present={}, body present={}). Not repairing: {}.",
          number,
          Hex.toHexString(mappedTo.toArray),
          bestHash.toHexString,
          headerPresent,
          bodyPresent,
          reason
        )

  /** CQ-020-07: re-derive or refetch the SNAP pivot's and genesis's bodies when an earlier version stored them without
    * their content (see [[StoredBodyRepair]]).
    */
  def repairStoredBodies(): Unit =
    StoredBodyRepair
      .run(blockchainReader, blockchainWriter, storagesInstance.storages.appStateStorage)
      .foreach { o =>
        o.action match
          case StoredBodyCheck.Action.Write(_, replacing) =>
            log.warn(
              "Repaired {} body: block {} {} rewritten with the empty body its header commits to (was: {})",
              o.label,
              o.number,
              o.hash.toHexString,
              replacing.getOrElse("absent")
            )
          case StoredBodyCheck.Action.Remove(reason) =>
            log.warn(
              "Removed {} body of block {} {}: it contradicts its header ({}). Refetch from peers armed: {}",
              o.label,
              o.number,
              o.hash.toHexString,
              reason,
              o.refetchArmed
            )
          case other =>
            log.warn(
              "{} body of block {} {} is missing although the backfill claimed it ({}). Refetch from peers armed: {}",
              o.label,
              o.number,
              o.hash.toHexString,
              other,
              o.refetchArmed
            )
      }

  /** `fukuii.history.chain`, resolved against this node's chain: a refusal is thrown as the start-up refusal
    * ([[StdNode.startupRefusal]]), so the caller reports one line and exits 1.
    */
  def checkHistoryAtStart(): Unit =
    // spec 018 C9 d10: the transaction-index window, before any writer of bodies runs
    storagesInstance.storages.appStateStorage.setTxIndexWindow(historySettings.transactions)
    StdNode
      .historyRefusal(
        instanceConfig.config,
        instanceConfig.blockchains.network,
        blockchainConfig,
        storagesInstance.storages.appStateStorage,
        n => blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = StdNode.fullSyncCertain(
          syncConfig.doSnapSync,
          checkpointImport = syncConfig.checkpointSyncFile.isDefined || syncConfig.checkpointSyncUrl.isDefined
        )
      )
      .foreach(message => throw StdNode.startupRefusal(message))

  /** Spec 018 C9 d6: the held range of history, derived once at start from what the datadir recorded, and held for the
    * Status and BlockRangeUpdate sends and the range methods of JSON-RPC. After [[repairStoredBodies]], which may lower
    * the body cursor; before the P2P server and the RPC servers start.
    */
  def deriveHistoryRange(): Unit =
    storagesInstance.storages.appStateStorage.historyRange.deriveAtStart()

  def fixDatabase(): Unit =
    val bestBlockInfo = storagesInstance.storages.appStateStorage.getBestBlockInfo()
    if bestBlockInfo.hash == ByteString.empty && bestBlockInfo.number > 0 then
      log.warn("Fixing best block hash into database for block {}", bestBlockInfo.number)
      storagesInstance.storages.blockNumberMappingStorage.get(bestBlockInfo.number) match
        case Some(hash) =>
          log.warn("Putting {} as the best block hash", Hex.toHexString(hash.toArray))
          storagesInstance.storages.appStateStorage.putBestBlockInfo(bestBlockInfo.copy(hash = hash)).commit()
        case None =>
          log.error("No block found for number {} when trying to fix database", bestBlockInfo.number)

class StdNode(
    _instanceConfig: com.chipprbots.ethereum.utils.InstanceConfig = com.chipprbots.ethereum.utils.Config
) extends BaseNode
    with StdMiningBuilder:
  override lazy val instanceConfig: com.chipprbots.ethereum.utils.InstanceConfig = _instanceConfig

object StdNode:

  /** How far a stratum start got (spec 023 S5b-4, forge W2): a deferred start that the unfence retries goes on from the
    * part that failed, the JobManager spawned once.
    */
  final class StratumStartProgress:
    val jobs = new AtomicReference[
      Option[org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.stratum.job.JobManager.Command]]
    ](None)
    val eventsOpen = new java.util.concurrent.atomic.AtomicBoolean(false)
    val minersStarted = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** What a production start step becomes on a node fenced while it starts (forge W1): its deferred form. */
  def deferredWhileFenced(step: StartStep): StartStep = step match
    case StartStep.StartMining      => StartStep.DeferMining
    case StartStep.StartStratumJobs => StartStep.DeferStratumJobs
    case other                      => other

  /** The TUI's `q` (B-452): the terminal is restored first (its raw mode and alternate screen, whatever the stop then
    * does), then the node stops through [[StopSignal.stopThenExit]], and `exit` comes only once that stop has ended,
    * with its status (or `halt` when the stop died of a [[VirtualMachineError]]). `stop` is [[BaseNode.stopForExit]].
    */
  def tuiQuit(
      tui: Tui,
      stop: () => Boolean,
      exit: Int => Unit,
      halt: Int => Unit = code => Runtime.getRuntime.halt(code)
  ): () => Unit =
    TuiUpdater.restoreThenQuit(tui, () => StopSignal.stopThenExit("TUI quit", stop, exit, halt = halt))

  /** The name of the stop's last step, whose completion makes a stop clean (B-426). */
  val CloseDatabase: String = "database close"

  /** The budget of a stop step that only signals or closes something in memory (B-426): milliseconds when it works. */
  val QuickStepBudget: FiniteDuration = 5.seconds

  /** How long a SIGTERM waits for the requests in flight (spec 023 T068): the configured `admin.drain-timeout`, but at
    * most half of `shutdown-timeout`. The stop's steps are each bounded by `shutdown-timeout` and the supervisor's
    * grace period is sized for them, so the drain, the first of fifteen, may not take as much as a step of its own. Its
    * usual cost is nothing (no request in flight); half is what a long `eth_call` gets. With `shutdown-timeout = Inf`
    * it is `admin.drain-timeout` alone. `POST /lifecycle/stop` is not capped: it drains before the stop begins, bounded
    * by `admin.drain-timeout` or its own `timeoutSeconds`.
    */
  def sigtermDrainBound(drainTimeout: FiniteDuration, shutdownTimeout: Duration): FiniteDuration =
    shutdownTimeout match
      case finite: FiniteDuration => drainTimeout.min(finite / 2)
      case _                      => drainTimeout

  /** What a step that bounds its own wait is given on top of it, so its own wait ends it (B-426). */
  val OwnWaitMargin: FiniteDuration = 2.seconds

  /** How long the stop waits for discovery to release its runtime (task #52). */
  val DiscoveryRuntimeWait: FiniteDuration = 10.seconds

  /** How long the database's close waits for a block import under way to commit before it closes regardless (B-426).
    * One block: milliseconds on ETC, seconds for a full Ethereum block executed cold.
    */
  val ImportWait: FiniteDuration = 30.seconds

  /** Closes the database once no block import is under way (B-426): `exclusively(wait)(body)` runs `body` holding the
    * chain insert lock exclusively, if it can be had within `wait` (the block every import path holds it for has
    * committed), and gives `None` otherwise. An import still running after `importWait` does not hold the close off: it
    * closes regardless, and RocksDB's close waits for that import's write in progress. The close itself is never cut.
    */
  private[nodebuilder] def closeAfterImports(
      importWait: FiniteDuration,
      exclusively: FiniteDuration => (() => Unit) => Option[Unit],
      close: () => Unit,
      report: ShutdownSequence.Report = ShutdownSequence.Report.log
  ): Unit =
    val started = System.nanoTime()
    exclusively(importWait) { () =>
      report.info(
        s"[SHUTDOWN] No block import under way (waited ${(System.nanoTime() - started) / 1000000} ms): " +
          "closing the database"
      )
      close()
    } match
      case Some(_) => ()
      case None =>
        report.warn(
          s"[SHUTDOWN] A block import still runs after $importWait: the database closes regardless, after that " +
            "import's write in progress"
        )
        close()

  /** The repairs a start makes of the datadir before anything reads it (spec 018 C4b part 4; B-251): on the unified
    * state layout, the reconciliation (and what comes before it); on the hash layout, its own two repairs, which trust
    * the best block or the index and would undo the reconciliation. Never both. A datadir stamped for the unified
    * layout, opened with the guard off, gets to neither: the layout guard refused it where the storages were built
    * (data-model 5.3).
    */
  private[nodebuilder] def repairsAtStart(holdsStateInPlace: Boolean)(onUnified: () => Unit, onHash: () => Unit): Unit =
    if holdsStateInPlace then onUnified() else onHash()

  /** The history policy's start-up check (spec 018 C9 decision 3): the refusal's message, or None after recording the
    * configured cutoff (cursors raised in the same synced write) and logging its WARNs. A missing `history.chain` key
    * is `none`.
    */
  def historyRefusal(
      config: com.typesafe.config.Config,
      network: String,
      chain: com.chipprbots.ethereum.utils.BlockchainConfig,
      appState: AppStateStorage,
      canonicalHeader: BigInt => Option[com.chipprbots.ethereum.domain.BlockHeader],
      fullSyncCertain: Boolean,
      nowSeconds: Long = System.currentTimeMillis() / 1000
  ): Option[String] =
    import com.chipprbots.ethereum.db.storage.history.HistoryPolicy
    import com.chipprbots.ethereum.db.storage.history.HistoryStartup
    val raw = if config.hasPath("history.chain") then config.getString("history.chain") else "none"
    HistoryPolicy.of(raw, network, chain) match
      case Left(why) => Some(s"Refusing to start: $why")
      case Right(policy) =>
        val facts = HistoryStartup.factsOf(
          appState,
          canonicalHeader,
          fullSyncCertain = fullSyncCertain,
          proofOfStake = chain.terminalTotalDifficulty.isDefined,
          nowSeconds = nowSeconds,
          namedPoints = chain.historyPoints.toSeq.sortBy(_._2.number).map(_._1)
        )
        HistoryStartup.run(policy, appState, facts)

  /** Whether this node is certain to sync from genesis, so that `pivot` has no pivot (spec 018 C9 d1a): SNAP off and no
    * checkpoint import configured (an import records its block as the pivot).
    */
  def fullSyncCertain(doSnapSync: Boolean, checkpointImport: Boolean): Boolean = !doSnapSync && !checkpointImport

  /** The refusal to start, for the caller (`Fukuii.run`) to report. */
  def startupRefusal(message: String): EngineApiStartupRefusal = new EngineApiStartupRefusal(message)

  /** Forces the Engine API secret and throws [[EngineApiStartupRefusal]] if it is refused. */
  def failIfRefused(thunk: => Any): Unit =
    engineApiRefusal(thunk).foreach(m => throw startupRefusal(m))

  /** The message of a refused Engine API secret, if the secret is refused (B-246). `thunk` forces it. */
  def engineApiRefusal(thunk: => Any): Option[String] =
    try
      val _ = thunk
      None
    catch
      case e @ (_: IllegalStateException | _: java.io.IOException | _: IllegalArgumentException) =>
        Some(e.getMessage)

  /** The objects the Engine API listener's bind and close touch on an IO fibre, initialised on the calling thread (the
    * start-up thread; pekko-typed-api TL3, B-194): a failed initialiser surfaces at start-up, never on a fibre.
    */
  def initialiseEngineApiObjects(): Unit =
    val _ = (
      EngineApiMetrics,
      com.chipprbots.ethereum.consensus.engine.EngineApiHttpServer,
      com.chipprbots.ethereum.consensus.engine.EngineApiListener,
      com.chipprbots.ethereum.consensus.engine.EngineCallLog.Node,
      com.chipprbots.ethereum.jsonrpc.RpcCallStats.Node,
      com.chipprbots.ethereum.tls.TlsServerEngine,
      com.chipprbots.ethereum.tls.ListenerId.EngineApi
    )

  /** Waits for the Engine API bind. A failure, or no answer in `timeout`, is a message naming the address and the key
    * to change, for the caller to log before it exits.
    */
  def awaitEngineApiBind[A](
      bind: scala.concurrent.Future[A],
      interface: String,
      port: Int,
      timeout: scala.concurrent.duration.FiniteDuration
  ): Either[String, A] =
    try Right(scala.concurrent.Await.result(bind, timeout))
    catch
      case scala.util.control.NonFatal(e) =>
        Left(
          s"Refusing to start: the Engine API cannot bind $interface:$port (${e.getClass.getSimpleName}: ${e.getMessage}). " +
            "The consensus client could never reach this node, which would not sync. Free the port, or set " +
            "network.engine-api.port (each instance on one host needs its own)."
        )

  /** Waits for the JSON-RPC HTTP(S) bind. A failure, or no answer in `timeout`, is a message for the refusal: it names
    * the address, the reason (for TLS, the key and file that cannot be used) and the keys to change.
    */
  /** As [[awaitJsonRpcHttpBind]], for the WebSocket listener over TLS (spec 030 FR-011). */
  def awaitJsonRpcWsBind[A](
      bind: => scala.concurrent.Future[A],
      interface: String,
      port: Int,
      timeout: scala.concurrent.duration.FiniteDuration
  ): Either[String, A] =
    try Right(scala.concurrent.Await.result(bind, timeout))
    catch
      case scala.util.control.NonFatal(e) =>
        Left(
          s"Refusing to start: the JSON-RPC WebSocket server cannot start on $interface:$port " +
            s"(${e.getClass.getSimpleName}: ${e.getMessage}). Fix network.rpc.ws (interface, port, tls), or set " +
            "network.rpc.ws.enabled = false."
        )

  /** Waits for the admin listener's bind: a failure, or no answer in `timeout`, is the refusal's message. */
  def awaitAdminBind[A](
      bind: => scala.concurrent.Future[A],
      interface: String,
      port: Int,
      timeout: scala.concurrent.duration.FiniteDuration
  ): Either[String, A] =
    try Right(scala.concurrent.Await.result(bind, timeout))
    catch
      case scala.util.control.NonFatal(e) =>
        Left(
          s"Refusing to start: the admin server cannot bind $interface:$port " +
            s"(${e.getClass.getSimpleName}: ${e.getMessage}). Free the port, change admin.port, or set " +
            "admin.enabled = false."
        )

  def awaitJsonRpcHttpBind[A](
      bind: => scala.concurrent.Future[A],
      interface: String,
      port: Int,
      timeout: scala.concurrent.duration.FiniteDuration
  ): Either[String, A] =
    try Right(scala.concurrent.Await.result(bind, timeout))
    catch
      case scala.util.control.NonFatal(e) =>
        Left(
          s"Refusing to start: the JSON-RPC HTTP server cannot start on $interface:$port " +
            s"(${e.getClass.getSimpleName}: ${e.getMessage}). Fix network.rpc.http (mode, interface, port, " +
            "tls, certificate), or set network.rpc.http.enabled = false."
        )

  /** Should the Engine API bind after the ETH JSON-RPC server rather than before it?
    *
    * Only when the readiness probe targets the Engine API port. hive's `ethereum/sync` simulator probes 8551 on the
    * sink node, then calls eth_getBlockByNumber on 8545 about 200 ms later; with 8551 bound first that call lost the
    * race to the 8545 bind — `connection refused`, measured ~10 ms short on 14acbe402. Every other simulator probes
    * 8545 and then drives 8551 immediately, which needs the opposite order. Hence: the probed port binds last.
    */
  def engineApiBindsLast(readinessPort: Option[Int], engineApiPort: Int): Boolean =
    readinessPort.contains(engineApiPort)

/** The node cannot start, for a reason the operator can fix: a refused Engine API secret file, or an Engine API port it
  * cannot bind. It carries only the operator-facing message, no cause and no stack trace, which the caller prints and
  * logs once before it exits 1 (B-246).
  */
final class EngineApiStartupRefusal(message: String) extends RuntimeException(message, null, false, false)
