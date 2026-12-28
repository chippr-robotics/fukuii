package com.chipprbots.ethereum.nodebuilder

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.console.StartupPhase
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.utils.Role

/** Spec 023 S3: the start as a list, per role (`contracts/role-matrix.md`, "Start plan"). S4 adds the admin listener to
  * every role, right after the storage phase and before P2P and the RPC servers.
  */
class StartPlanSpec extends AnyFlatSpec with Matchers:
  import StartStep.*

  /** `BaseNode.start()` as it was before roles (staging 39fe6b198, StdNode.scala:96-214), with the RPC and Engine API
    * binds in the order the readiness probe asks for (RpcBindOrderSpec).
    */
  private def before(rpcAndEngine: List[StartStep]): List[StartStep] =
    List(
      CheckEngineApiSecret,
      CheckNodeAllowlist,
      RefuseUnfinishedImport,
      CheckDatadirChainRecord,
      CheckHistory,
      CheckTls,
      CheckStratumJobs,
      CheckForkBanner,
      StartIdentityReload,
      StartTuiFrames,
      StartMetricsClient,
      RepairsAtStart,
      LoadGenesisData,
      RecordDatadirChain,
      RepairStoredBodies,
      DeriveHistoryRange,
      ImportChainData,
      RefuseRegularSyncWithNoState,
      TuiStarted(StartupPhase.Storage),
      StartAdminServer,
      StartAllowlistReload,
      StartServer,
      LoadStaticNodes,
      StartPortForwarding,
      StartPeerManager,
      StartDiscoveryManager,
      TuiStarted(StartupPhase.Network),
      BindInvalidChainReporter,
      BindDesignatedHead,
      BindBranchHandOff,
      WarnOnExposedNamespaces
    ) ++ rpcAndEngine ++ List(
      StartJsonRpcWsServer,
      StartJsonRpcIpcServer,
      TuiStarted(StartupPhase.Api),
      StartSyncController,
      StartMining,
      StartStratumJobs,
      TuiStarted(StartupPhase.Sync),
      RunDBConsistencyCheck,
      StartPeriodicDBConsistencyCheck,
      StartTuiUpdater,
      TuiStarted(StartupPhase.Checks)
    )

  private def plan(role: Role, engineApiBindsLast: Boolean = false) =
    StartPlan.steps(RoleProfile.of(role), engineApiBindsLast)

  "ingest's start" should "be the start as it was before roles, the probed port bound last" taggedAs UnitTest in {
    plan(Role.Ingest, engineApiBindsLast = false) shouldBe
      before(List(StartEngineApiServer, StartJsonRpcHttpServer))
    plan(Role.Ingest, engineApiBindsLast = true) shouldBe
      before(List(StartJsonRpcHttpServer, StartEngineApiServer))
  }

  private val NeverOnAFollower = Set[StartStep](
    CheckEngineApiSecret,
    CheckStratumJobs,
    CheckForkBanner,
    ImportChainData,
    RefuseRegularSyncWithNoState,
    StartAllowlistReload,
    StartServer,
    LoadStaticNodes,
    StartPortForwarding,
    StartPeerManager,
    StartDiscoveryManager,
    BindInvalidChainReporter,
    BindDesignatedHead,
    BindBranchHandOff,
    StartEngineApiServer,
    StartSyncController,
    StartMining,
    StartStratumJobs
  )

  private val StoreSteps = Set[StartStep](
    RefuseUnfinishedImport,
    CheckDatadirChainRecord,
    CheckHistory,
    RepairsAtStart,
    LoadGenesisData,
    RecordDatadirChain,
    RepairStoredBodies,
    DeriveHistoryRange,
    ImportChainData,
    RunDBConsistencyCheck,
    StartPeriodicDBConsistencyCheck
  )

  "a follower's start" should "be ingest's, less P2P, discovery, the Engine API, sync and mining" taggedAs UnitTest in {
    List(Role.Replica, Role.Archive).foreach { role =>
      List(false, true).foreach { last =>
        plan(role, last) shouldBe plan(Role.Ingest, last).filterNot(NeverOnAFollower)
      }
      plan(role).filter(StoreSteps) shouldBe plan(Role.Ingest).filter(StoreSteps).filterNot(_ == ImportChainData)
      (plan(role) should contain).allOf(StartJsonRpcHttpServer, StartJsonRpcWsServer, StartJsonRpcIpcServer)
    }
  }

  "a follower's start" should "be this list, independently of ingest's" taggedAs UnitTest in {
    plan(Role.Replica) shouldBe List(
      CheckNodeAllowlist,
      RefuseUnfinishedImport,
      CheckDatadirChainRecord,
      CheckHistory,
      CheckTls,
      StartIdentityReload,
      StartTuiFrames,
      StartMetricsClient,
      RepairsAtStart,
      LoadGenesisData,
      RecordDatadirChain,
      RepairStoredBodies,
      DeriveHistoryRange,
      TuiStarted(StartupPhase.Storage),
      StartAdminServer,
      TuiStarted(StartupPhase.Network),
      WarnOnExposedNamespaces,
      StartJsonRpcHttpServer,
      StartJsonRpcWsServer,
      StartJsonRpcIpcServer,
      TuiStarted(StartupPhase.Api),
      TuiStarted(StartupPhase.Sync),
      RunDBConsistencyCheck,
      StartPeriodicDBConsistencyCheck,
      StartTuiUpdater,
      TuiStarted(StartupPhase.Checks)
    )
    plan(Role.Archive) shouldBe plan(Role.Replica)
  }

  "sim's start" should "be a follower's, less every step on a store" taggedAs UnitTest in {
    plan(Role.Sim) shouldBe plan(Role.Replica).filterNot(StoreSteps)
    plan(Role.Sim) should contain(StartJsonRpcHttpServer)
  }

  "every role" should "pass each TUI phase in order, once" taggedAs UnitTest in {
    Role.values.foreach { role =>
      plan(role).collect { case TuiStarted(p) => p } shouldBe
        List(StartupPhase.Storage, StartupPhase.Network, StartupPhase.Api, StartupPhase.Sync, StartupPhase.Checks)
    }
  }

  "the profiles" should "bind P2P, the Engine API and the miner on ingest only" taggedAs UnitTest in {
    val ingest = RoleProfile.of(Role.Ingest)
    (ingest.bindsP2P, ingest.bindsDiscovery, ingest.bindsEngineApi, ingest.startsSync, ingest.mayMine) shouldBe
      (true, true, true, true, true)
    Role.values.filterNot(_ == Role.Ingest).foreach { role =>
      val p = RoleProfile.of(role)
      List(p.bindsP2P, p.bindsDiscovery, p.bindsEngineApi, p.startsSync, p.mayMine) shouldBe List.fill(5)(false)
      p.opensStore shouldBe (role != Role.Sim)
    }
  }

  // spec 023 T065 (S5b-4, B-824): a fenced ingest start
  "a fenced ingest start" should "raise the fence after the metrics client, and start nothing that imports or binds the Engine API" taggedAs UnitTest in {
    List(false, true).foreach { last =>
      val engineAt =
        if last then List(StartJsonRpcHttpServer, InitialiseEngineApi)
        else List(InitialiseEngineApi, StartJsonRpcHttpServer)
      val expected = before(
        if last then List(StartJsonRpcHttpServer, StartEngineApiServer)
        else List(StartEngineApiServer, StartJsonRpcHttpServer)
      )
        .filterNot(Set[StartStep](ImportChainData, StartSyncController, StartEngineApiServer, StartJsonRpcHttpServer))
      val fenced = StartPlan.steps(RoleProfile.of(Role.Ingest), last, fenced = true)
      // the fence right after the metrics client, before any repair, the admin listener, P2P or RPC
      fenced.indexOf(EnterFence) shouldBe fenced.indexOf(StartMetricsClient) + 1
      fenced.indexOf(EnterFence) should be < fenced.indexOf(RepairsAtStart)
      fenced.indexOf(EnterFence) should be < fenced.indexOf(StartAdminServer)
      // nothing that imports, binds the Engine API, mines or serves stratum
      fenced should contain noneOf (
        ImportChainData,
        StartSyncController,
        StartEngineApiServer,
        StartMining,
        StartStratumJobs
      )
      // the Engine API's objects are made where its bind was, and the mining starts are deferred where they were
      fenced.filter(s => s == InitialiseEngineApi || s == StartJsonRpcHttpServer) shouldBe engineAt
      fenced.filter(s => s == DeferMining || s == DeferStratumJobs) shouldBe List(DeferMining, DeferStratumJobs)
      fenced.filterNot(
        Set[StartStep](EnterFence, InitialiseEngineApi, StartJsonRpcHttpServer, DeferMining, DeferStratumJobs)
      ) shouldBe expected.filterNot(Set[StartStep](StartMining, StartStratumJobs))
    }
  }

  it should "leave an unfenced start, and every other role's, as it was" taggedAs UnitTest in {
    Role.values.foreach { role =>
      StartPlan.steps(RoleProfile.of(role), engineApiBindsLast = false, fenced = false) shouldBe plan(role)
    }
  }

  "a fence taken while the node starts" should "turn the miner's and stratum's starts into their deferred forms (forge W1)" taggedAs UnitTest in {
    StdNode.deferredWhileFenced(StartStep.StartMining) shouldBe StartStep.DeferMining
    StdNode.deferredWhileFenced(StartStep.StartStratumJobs) shouldBe StartStep.DeferStratumJobs
    // every other step is left as it is
    StdNode.deferredWhileFenced(StartStep.StartSyncController) shouldBe StartStep.StartSyncController
  }
