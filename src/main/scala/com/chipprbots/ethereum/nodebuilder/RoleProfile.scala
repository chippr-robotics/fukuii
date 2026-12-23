package com.chipprbots.ethereum.nodebuilder

import com.chipprbots.ethereum.console.StartupPhase
import com.chipprbots.ethereum.utils.Role

/** What a process of one role binds and starts (spec 023 FR-002, FR-008; `contracts/role-matrix.md`).
  *
  * @param bindsP2P
  *   the P2P server, static nodes, the peer manager, port forwarding and the allowlist reload
  * @param bindsDiscovery
  *   discv4/v5 and the DNS walk
  * @param bindsEngineApi
  *   the Engine API and its consumers on the import path; a configured Engine API is still off unless this holds
  * @param startsSync
  *   the `SyncController` (SNAP or full, Engine-API-driven on an ETH chain) and a chain file import; a follower's apply
  *   loop is spec 026's
  * @param mayMine
  *   the miner and the stratum JobManager and server (spec 031)
  * @param opensStore
  *   the start-up repairs, the genesis, the datadir record and the consistency checks: a process with no store of its
  *   own (`sim`) runs none of them
  */
final case class RoleProfile(
    role: Role,
    bindsP2P: Boolean,
    bindsDiscovery: Boolean,
    bindsEngineApi: Boolean,
    startsSync: Boolean,
    mayMine: Boolean,
    opensStore: Boolean
)

object RoleProfile:

  def of(role: Role): RoleProfile = role match
    case Role.Ingest =>
      RoleProfile(
        role,
        bindsP2P = true,
        bindsDiscovery = true,
        bindsEngineApi = true,
        startsSync = true,
        mayMine = true,
        opensStore = true
      )
    // a follower holds a store and serves it; 026 adds the apply loop that moves its head
    case Role.Replica | Role.Archive =>
      RoleProfile(
        role,
        bindsP2P = false,
        bindsDiscovery = false,
        bindsEngineApi = false,
        startsSync = false,
        mayMine = false,
        opensStore = true
      )
    case Role.Sim =>
      RoleProfile(
        role,
        bindsP2P = false,
        bindsDiscovery = false,
        bindsEngineApi = false,
        startsSync = false,
        mayMine = false,
        opensStore = false
      )

/** One step of `BaseNode.start()`, in the order [[StartPlan.steps]] gives. Each maps to one of the node's own methods
  * (`BaseNode.execute`); a step a role does not take is not in its plan.
  */
enum StartStep:
  case CheckEngineApiSecret
  case CheckNodeAllowlist
  case RefuseUnfinishedImport
  case CheckDatadirChainRecord
  case CheckHistory
  case CheckTls
  case CheckStratumJobs
  case CheckForkBanner
  case StartIdentityReload
  case StartTuiFrames
  case StartMetricsClient
  case RepairsAtStart
  case LoadGenesisData
  case RecordDatadirChain
  case RepairStoredBodies
  case DeriveHistoryRange
  case ImportChainData
  case RefuseRegularSyncWithNoState
  case StartAdminServer
  case StartAllowlistReload
  case StartServer
  case LoadStaticNodes
  case StartPortForwarding
  case StartPeerManager
  case StartDiscoveryManager
  case BindInvalidChainReporter
  case BindDesignatedHead
  case BindBranchHandOff
  case WarnOnExposedNamespaces
  case StartJsonRpcHttpServer
  case StartEngineApiServer
  case StartJsonRpcWsServer
  case StartJsonRpcIpcServer
  case StartSyncController
  case StartMining
  case StartStratumJobs

  /** A fenced start (spec 023 T065): the fence signal raised, the lifecycle `Fenced`, the state recovery refusing. */
  case EnterFence

  /** A fenced start: the Engine API's objects initialised on the start-up thread (TL3), its listener not bound. */
  case InitialiseEngineApi

  /** A fenced start: `StartMining`, left for the first unfence. */
  case DeferMining

  /** A fenced start: `StartStratumJobs`, left for the first unfence. */
  case DeferStratumJobs
  case RunDBConsistencyCheck
  case StartPeriodicDBConsistencyCheck
  case StartTuiUpdater
  case TuiStarted(phase: StartupPhase)

object StartPlan:
  import StartStep.*

  /** The start, as a list: what [[BaseNode.start]] executes, one step after the other, for this role.
    *
    * On `ingest` it is the start as it was before roles (spec 023 S3, no behaviour change); `StartPlanSpec` holds the
    * golden list. Each other role takes the same steps in the same order, less the ones its profile excludes.
    *
    * @param engineApiBindsLast
    *   [[StdNode.engineApiBindsLast]]: the port the readiness probe targets binds last
    * @param fenced
    *   an `ingest` datadir with `fleet.fenced` (spec 023 T065): the fence goes up before the store is repaired, and
    *   nothing that imports or binds the Engine API starts (no chain file, no sync, no Engine API listener, no miner,
    *   no stratum); the first unfence starts them. Every other step is the same.
    */
  def steps(profile: RoleProfile, engineApiBindsLast: Boolean, fenced: Boolean = false): List[StartStep] =
    def when(cond: Boolean)(s: StartStep*): List[StartStep] = if cond then s.toList else Nil
    val store = profile.opensStore
    val p2p = profile.bindsP2P
    val engine = profile.bindsEngineApi

    // Phase -1, before anything binds or writes: B-246 (the Engine API's JWT secret), spec 030 FR-053 (static nodes and
    // bootnodes on the node allowlist), B-1145 (an offline chain import that did not finish: before the checks that
    // record something), spec 024 DC-6 and spec 023 data-model §4 (the datadir's chain and role), the
    // history policy (spec 018 C9), spec 030 FR-010 (every TLS listener's material), spec 031 S2 (the stratum JobManager), spec 036 (the fork banner's settings)
    val checks =
      when(engine)(CheckEngineApiSecret) ++
        // every role: the RPC services read the allowlist too, and would refuse it later, with a stack trace
        List(CheckNodeAllowlist) ++
        when(store)(RefuseUnfinishedImport, CheckDatadirChainRecord, CheckHistory) ++
        List(CheckTls) ++
        when(profile.mayMine)(CheckStratumJobs) ++
        // spec 036: the fork banner's settings, read before anything binds; the observer starts with the sync
        when(profile.startsSync)(CheckForkBanner) ++
        List(StartIdentityReload, StartTuiFrames)

    // Phase 1: the metrics listener, then the store's repairs, the genesis, the datadir record, the stored bodies, the
    // history range and a chain file, before P2P and RPC read any of it; then the admin listener (every role)
    val storage =
      List(StartMetricsClient) ++
        // after the metrics client (the objects it builds register with it), before any repair, P2P or RPC
        when(fenced)(EnterFence) ++
        when(store)(RepairsAtStart, LoadGenesisData, RecordDatadirChain, RepairStoredBodies, DeriveHistoryRange) ++
        // a chain file writes blocks: only the role that imports does (a follower's head is its apply loop's, 026)
        when(store && profile.startsSync && !fenced)(ImportChainData) ++
        when(store && profile.startsSync)(RefuseRegularSyncWithNoState) ++
        List(TuiStarted(StartupPhase.Storage)) ++
        // the admin listener (spec 023 S4), on every role: before P2P and the RPC servers, so that a node that is still
        // starting can be probed, and `fukuii.admin.enabled = false` is the one thing that turns it off
        List(StartAdminServer)

    // Phase 2: P2P binds before the RPC servers: hive probes discovery once the RPC port is up (the discv4 suite)
    val network =
      when(p2p)(StartAllowlistReload, StartServer, LoadStaticNodes, StartPortForwarding, StartPeerManager) ++
        when(profile.bindsDiscovery)(StartDiscoveryManager) ++
        List(TuiStarted(StartupPhase.Network))

    // Phase 3: the import path's Engine API channels before the sync controller; then the servers, the port the
    // readiness probe targets last (StdNode.engineApiBindsLast)
    val engineStep = if fenced then InitialiseEngineApi else StartEngineApiServer
    val rpcAndEngine =
      if !engine then List(StartJsonRpcHttpServer)
      else if engineApiBindsLast then List(StartJsonRpcHttpServer, engineStep)
      else List(engineStep, StartJsonRpcHttpServer)
    val api =
      when(engine)(BindInvalidChainReporter, BindDesignatedHead, BindBranchHandOff) ++
        List(WarnOnExposedNamespaces) ++
        rpcAndEngine ++
        List(StartJsonRpcWsServer, StartJsonRpcIpcServer, TuiStarted(StartupPhase.Api))

    // Phase 5: background work
    val background =
      when(profile.startsSync && !fenced)(StartSyncController) ++
        when(profile.mayMine && !fenced)(StartMining, StartStratumJobs) ++
        when(profile.mayMine && fenced)(DeferMining, DeferStratumJobs) ++
        List(TuiStarted(StartupPhase.Sync))

    // Phase 6: maintenance
    val maintenance =
      when(store)(RunDBConsistencyCheck, StartPeriodicDBConsistencyCheck) ++
        List(StartTuiUpdater, TuiStarted(StartupPhase.Checks))

    checks ++ storage ++ network ++ api ++ background ++ maintenance
