# Spec 023 citation audit — staging 3d475f6fc (0.14.20), 2026-12-11 (B-811)

Read-only. Paths are relative to `src/main/scala/com/chipprbots/ethereum/` unless they start with `src/`, `ops/`,
`docs/`, `specs/` or `changelog.d/`. "Holds" means the claim attached to the citation is still true. 480 commits since
the research tree (0f1a904).

## (A) research.md §2 inventory

### §2.1 Code: corrections

| Row as written | Now | Holds? / correction |
| --- | --- | --- |
| `runtime/FukuiiRuntime.scala` 90 lines, "isMultiInstance has no other caller" | **110 lines**. `isMultiInstance` :108-110 still has no caller. | Delete still correct, but the file now also calls `ConfigValidator.stateGuardErrors` (:89), `DeploymentDerivation.errors` (:94, B-794 a88576174), `removedKeyWarnings` (:100) and `NodeStartup.startOrShutDown` (:38). |
| `runtime/ChainInstance.scala` 32 | 32 | Holds. `runtime/` is 142 lines, not 122 (also spec.md:129, research §1). |
| `App.scala:264-271` `case Some("runtime")`, 8 lines; help 144–219 does not mention it | **`App.scala:379-390`** (12 lines; calls `JvmFlagGuard.check()` and `deps.exit(NodeStartup.FailedExitCode)`). Help is `showHelp` :191-284 and still omits `runtime`. | Partly. New: `"runtime"` is in `App.commands` (:39) and `ChainSpec.ReservedKeys` (`chainspec/ChainSpec.scala:100`). Keep both so T029's error path stays reachable (a registry key `runtime` stays refused). |
| `InstanceConfig.scala:29` `instanceId`; `:67` fallback | Param **:30** (`class InstanceConfig(rawConfig, val instanceId = "default")`), doc **:27-28**, fallback **:76-77** | Holds. The first param is now `rawConfig`; `val config` is `DeploymentDerivation.inject(rawConfig, blockchains)` (:38). |
| `InstanceConfigProvider` KEEP | :224 | KEEP holds; its doc ("per-instance") gets a reword. |
| `Config.scala:25-27` doc sentence; `extends InstanceConfig(..., "default")` | Doc **:26-27**, extends **:29** | Holds. |
| `NodeBuilder.scala:112` ActorSystem name | **:114** (`ActorSystemBuilder` :109-114) | Holds. |
| `StdNode.scala:121` `Metrics.configure(..., instanceId)` | **:342** (in `startMetricsClient` :332) | Holds. |
| `StdNode.scala:284` thread name | **:804** (`PeriodicDBConsistencyCheck_${instanceId}` is an ActorSystem name, not a thread name) | Holds, with that wording fix. |
| `Metrics.scala:79-142` registry | `ConcurrentHashMap` import :3; `instances` **:102-103**; `forInstance` **:180-182**; `configure(config, instanceId)` doc **:184-197**, impl **:198-229** (Bug 29 WARN :208-225); `closeInstance` **:231-236** | **Deletion range is no longer contiguous.** :105-178 is new B-427/B-200 machinery (`defaultComposite`, `becomeDefault`, `unseatDefault`, `usingDefault`, `withDefaultForTest`, `withRegistryAddedForTest`): **KEEP**. There is no object-level `close` to keep (the instance `close()` is :48; shutdown uses `Metrics.get().close()`, StdNode step "metrics"). |
| `MetricsContainer.scala:6-11` Bug 29 comment | :6-11 | Holds. Keep :13-15 (B-427 first-touch note). |
| `EthTxService.scala:89-90` comment | **:96-101** (6 lines; also cites a stale "NodeBuilder line 72") | Holds (Reword). |
| `MetricsMultiInstanceSpec` ~45 lines | 36 lines, 3 cases | Holds. |
| `TestInstanceConfigProvider` + "~25 test files that use instanceConfig" | Exists. 7 test/it files mention `instanceConfig`. **9 test files** pass a second constructor arg (`new InstanceConfig(cfg, "<id>")`): RocksDbMemoryBudgetSpec, ExternalIpDetectionModeConfigSpec, NetworkProtocolConfigSpec, ChainToolExitSpec, HistoryMaintenanceWiringSpec, HistoryStartupRefusalSpec, StorageBuilderStateGuardSpec, StorageBuilderTrustSpec, EngineApiDefaultSpec | KEEP holds; T031's edit list is these 9 files. |
| `ConfigValidator.scala` KEEP ("removedKeyWarnings called from FukuiiRuntime.fromConfig; launcher is the other caller") | `removedKeyWarnings` :213, called from `validate` :73 and FukuiiRuntime :100 | KEEP holds. |

### §2.1 Code: NEW rows S1 must add (not in research §2)

| Path:line | What | Suggested verdict |
| --- | --- | --- |
| `nodebuilder/NodeStartup.scala:62-68` `startOrShutDown` + doc ("multi-instance runtime uses this") | Its only caller is FukuiiRuntime:38 (B-274) | **Delete**, with `src/test/.../nodebuilder/NodeStartupSpec.scala:136-150` (its 2 cases); `startOrExit` stays |
| `src/test/.../ConfigValidatorSpec.scala:267-272` "refuse it for an instance of a multi-instance run too" | Calls `runtime.FukuiiRuntime.fromConfig`; will not compile after T028 | **Delete** (T030 adds the replacement case) |
| `src/it/.../network/E2EHandshakeSpec.scala:46`, `sync/E2EStateTestSpec.scala:65`, `sync/E2ESyncSpec.scala:46`, `sync/RegularSyncItSpec.scala:24` | `Metrics.closeInstance("default")` before `Metrics.configure` | **Rewire**: T033 must give them a replacement (e.g. a `private[ethereum]` reset, or `unseatDefault`); deleting `closeInstance` breaks `IntegrationTest` |
| `src/test/.../blockchain/sync/PerInstanceConfigRatchetSpec.scala` (54 lines, B-796) | Ratchet that keeps `Config.config` out of `blockchain/sync` and `nodebuilder`; docstring justified by `fukuii runtime` | **KEEP** (per-node config DI is still right, and tests build their own `InstanceConfig`); **reword** :15-19; GT-1 decides whether to rename |
| `NodeBuilder.scala:170-171` (StorageBuilder `statePathLive` override), `:1772-1773` (engineApiController, "a ChainInstance…"), `:1871` (GraphQL, B-796), `:2267` (SNAP/audit, B-796), `:2490-2494` (`secureRandomAlgo` B-339, `buildMiningConfig` B-794) | Per-node config overrides whose comments cite the multi-instance run | **KEEP the code, reword the comments** |
| `consensus/mining/MiningConfigBuilder.scala:5-7`, `security/SecureRandomBuilder.scala:15-17`, `blockchain/sync/SyncController.scala:471-473`, `utils/InstanceConfig.scala:17-23,34-37,224` | Same comment pattern | **Reword** |
| `nodebuilder/StdNode.scala:1381` (`startupRefusal` doc: "or one instance of the multi-instance runtime") | Doc | **Reword** |
| `src/test/.../nodebuilder/StorageBuilderStateGuardSpec.scala:21-22`, `chainspec/DeploymentDerivationSpec.scala:223-225`, `chainspec/ProfileCommentSpec.scala:23,42-43` | Test comments; DeploymentDerivationSpec's case "derive each instance's protocol from its own chain" | Reword; keep the cases (per-`InstanceConfig` derivation is still what `Node` does) |
| `App.scala:39` (`"runtime"` in `commands`), `chainspec/ChainSpec.scala:100` (`ReservedKeys`) | Reserved word | **KEEP** (see App row above) |

### §2.2 Configuration and deployment

| Row | Now | Holds? |
| --- | --- | --- |
| `conf/multi-instance.conf` | Exists | Delete holds. Also: `ProfileCommentSpec` comments assume it (see above). |
| `metrics.conf:26` | **:41** (kamon `prometheus` block :37-44, comment :38-42) | Holds. Also regenerate `docs/tools/configurator-app/schema.json:61`, which embeds that comment. |
| `multi-etc-mordor/conf/multi-network.conf` | Exists | Holds. |
| `multi-etc-mordor/docker-compose.yml:39-50` | **:42-53** (mount :42-43, `-Dconfig.file` :50, `runtime` :53) | Holds. |
| `sepolia/fukuii-conf/multi-network.conf` | Exists | Holds. |
| `sepolia/docker-compose-multi.yml:47` | `runtime` **:51**; "4GB heap shared" :2 | Holds. |
| `sepolia/docker-compose.yml:19` "the runtime" | :19 | **False positive.** It means the container *runtime image* ("once the runtime image bakes JAVA_TOOL_OPTIONS"), not `fukuii runtime`, and the SC-001 grep does not match it. Make it optional. |

### §2.3 Documentation

| Row | Now | Holds? |
| --- | --- | --- |
| `pluggable-consensus-vision.md`, Orbita "line 117" | Banner **:7-14** present; sections at :74, :82, :105, :112, :151; Orbita sentence **:126**; also "fukuii runtime" box :88 | Holds (banner is done). |
| `CHANGELOG.md:18` KEEP | Runtime mention now **:2176** | KEEP holds, but CHANGELOG.md is not under `src/ ops/ docs/`, so the SC-001 grep never reaches it. Drop it from the expected list. |
| `kong-security.md:377` | :377 | Holds (false positive). |
| `ops/barad-dur/README.md:12,161,214` | :12, :161, :212-214 | Holds (false positive). |
| 018 spec FR-018 / research | not re-checked | — |

**NEW doc and changelog rows:**

| Path:line | What | Verdict |
| --- | --- | --- |
| `docs/operations/metrics-reference.md:30-32` | "Multi-instance caveat (Bug 29)" callout | **Delete** (with MetricsContainer :6-11) |
| `docs/adr/infrastructure/INF-007-jdk-25-baseline.md:50` | "`JvmFlagGuard` (called from `Fukuii.main`, the `runtime` launcher…)" | **Reword** |
| `docs/adr/infrastructure/INF-010-chain-registry.md:61-62` | "A `fukuii runtime` instance derives from its own chain" | Reword, or KEEP as ADR history |
| `changelog.d/B-794.breaking.md:12-13`, `changelog.d/B-796.fixed.md` | Unreleased fragments describing `fukuii runtime` fixes | These ship in the next CHANGELOG. S1's `.removed` fragment (T036) should supersede them, or they should be dropped if S1 lands in the same release |

### §2.4 and the SC-001 grep

- "No test outside MetricsMultiInstanceSpec exercises FukuiiRuntime": **false**. `ConfigValidatorSpec:270` calls `FukuiiRuntime.fromConfig`, and `NodeStartupSpec` tests the runtime-only `startOrShutDown`.
- **The grep pattern misses the current wording.** `fukuii-runtime|FukuiiRuntime|ChainInstance|instanceId|multi-instance` does not match "`fukuii runtime`" (with a space), "per-instance", "PerInstance", "multi-network" or "Bug 29". Most of the ~15 comment sites added by B-339, B-794 and B-796 escape it. Add `fukuii runtime\|Bug 29\|multi-network\|closeInstance\|forInstance\|startOrShutDown`. Also `--include=*.md` over `docs/` cannot reach `changelog.d/` or `CHANGELOG.md`.
- The KEEP rows the grep will still hit include `ProfileCommentSpec` and `StdNode.scala:1412` ("each instance on one host needs its own" port; it is about processes, so KEEP).

### Policy note for S1 (not a citation)

Since the inventory was written, B-339 (2026-11-24), B-794 (a88576174) and B-796 (d81ac0887, 2026-12-11) **fixed and extended** the runtime rather than freezing it. This is live investment in code that FR-006 retires. S1 is now larger: two more test files, the IT rewire, and about 15 comment sites. The user should confirm that FR-006 still stands before more per-instance fixes land.

## (B) tasks.md corrections by task ID

| Task | Cited | Now / correction |
| --- | --- | --- |
| T001 | spec 020 PR 5 window | **Moot.** PR 5a #1713 (`-source:3.7` + rewrite), PR 5b #1714, PR 6 #1717 (`-source:3.9`, build.sbt:66) and PR 7 #1722 all landed. Close it with that note. (`specs/020…/spec.md:7` and `specs/README.md:22` still say PR 5 is pending, which is stale in 020 itself.) |
| T002 | "expected 3,621 / 0 at 0.10.17" | CLAUDE.md now gives testEssential as 7,219 root tests (+ rlp 46, bytes 11, crypto 80). Re-measure. |
| T003 | §2.1–2.3 rows | Add the section (A) NEW rows; extend the grep. |
| T005, T006 | `utils/Role.scala` | Not present; free. |
| T007 | `base/fukuii.conf` | datadir is :6, then **`datadir = ${?FUKUII_DATADIR}` :9** (every Docker image sets `FUKUII_DATADIR=/app/data`: `docker/Dockerfile:116` etc.). Not considered by D-4/T041/T042. |
| T008 | InstanceConfig log line 80-83 | **:94-97** (network name :76-77). The class takes `rawConfig`. Read `chain`/`role` from `config` (derived) or `rawConfig`. |
| T009 | `checkPortClash` line 83 | **ConfigValidator.scala:251-283**; `validate` :67-81. It covers P2P, HTTP, WS, Engine, stratum; **no metrics port**, so data-model §5's "clash with … metrics" needs that added too. "WARN when admin interface not loopback" **conflicts with spec 030 FR-018** `tls/BindPolicy.scala:6-13`: a non-loopback plaintext listener is *refused* unless `tls.enabled` or `allow-insecure-bind`. The admin listener should be a `ListenerId` (`tls/TlsProfile.scala:21-29`) in `BindPolicy.listeners` (:49) and `checkTlsAtStart` (StdNode :114). Constitution VI/OPS-005 "zero-trust listeners" applies. |
| T011–T014 | new files | Free. T013: `SyncProtocol.Status` (:165-186: `Syncing`, `NotSyncing`, `SyncDone`) holds. |
| T015 | `InsecureJsonRpcHttpServer.scala:25-35`, `JsonRpcHttpServer.scala:52-54` | Bind is now **`override protected def bind()` :24-34**, driven by `ServerLifecycle` (`run() = lifecycle.start()` :22). Serialisation givens are **JsonRpcHttpServer.scala:68-71**. Consider `ServerLifecycle` plus the TLS path (`SecureJsonRpcHttpServer`) rather than a raw bind. |
| T016 | — | OK. |
| T017 | `trait Node` 1299-1381; `startJsonRpcHttpServer` 232-249; Phase 1; stop after `dataSource.close()` | `trait Node` **NodeBuilder.scala:2404-2534**. `startJsonRpcHttpServer` **StdNode.scala:653-667** (now `StdNode.awaitJsonRpcHttpBind`, refusal on failure). `start()` is **:96-214**, with Phase -1 (JWT, allowlist, datadir chain record, history, TLS, stratum, identity reload :97-120) and Phase 0 (TUI :124) before Phase 1 (:127). Shutdown is a `ShutdownSequence` of `Step`s (`shutDownOnce` :1008); `CloseDatabase` is the last step, :1091-1100. |
| T018 | — | OK. |
| T019/T020 | `rpc.http.interface = "0.0.0.0"`; devnet chain ids 1337/31337 in conf files | `0.0.0.0` is **refused at start** by BindPolicy without `allow-insecure-bind` or TLS. Since spec 024 slice 3 the registry validates every chain and fails fast, so `etc-devnet`/`eth-devnet` must be registry entries (`<key>-chain.conf` in `custom-chains-dir`, valid keys, consensus/genesis checks). A merged Engine API chain with `engine-api.enabled=false` is refused (`[EngineApiNotConfigured]`, `chainspec/DeploymentDerivation.scala:88-91`) unless it has no TTD. `ops/gorgoroth/conf/base-gorgoroth.conf`, `conf/hive.conf` and `scripts/ephemery/load-gen.py` (1337/31337 at :957) exist. |
| T024 | `RegularSyncMetrics.scala` | Still no import timer (counters/gauges :14-36+): claim holds. `BlockImporter` is ~2,100 lines; topic publishes are at :2050/:2083/:2097 (research §3's ":172" is stale). |
| T028 | `isMultiInstance` no other caller | Holds; also delete `NodeStartup.startOrShutDown` + spec, and `ConfigValidatorSpec:267-272`. |
| T029 | `App.scala` lines 264-271; `sys.exit(2)` | **:379-390**. The launcher now takes `StartupDeps` (`run(args, deps)` :291, `dispatch` :355), so use **`deps.exit(2)`**, not `sys.exit`, or `LauncherIntegrationSpec`'s harness cannot observe it. |
| T030 | `Fukuii.scala` "line ~55" | `ConfigValidator.validate(ConfigFactory.load().getConfig("fukuii"), offline = …)` **:52-58**. Note `validate` already runs `chainChecks` first. Replace the existing ConfigValidatorSpec:267-272 case. |
| T031 | InstanceConfig line 29, doc 26-27, line 67; Config.scala:27, 25-26 | InstanceConfig :30, doc :27-28, fallback :76-77. Config :29 (extends), doc :26-27. Fix the 9 test files listed in (A). |
| T032 | NodeBuilder:112, StdNode:121, StdNode:284 | **:114, :342, :804** |
| T033 | Metrics 79-142, MetricsContainer 6-11, metrics.conf:26, EthTxService:89-94 | Metrics: delete :3, :102-103, :180-236 only and **keep :105-178**. Rewire the 4 IT `closeInstance` callers. metrics.conf **:41**. EthTxService **:96-101**. Also `docs/operations/metrics-reference.md:30-32`. |
| T034 | MetricsMultiInstanceSpec | Holds. |
| T035 | ops files; compose `:19` | Paths hold; line numbers in (A). `sepolia/docker-compose.yml:19` is a false positive. |
| T036 | banner lines 7-14 | **Holds** (present). `changelog.d/README.md` exists. |
| T037 | `conf/*.conf` minus faucet/testmode/enterprise-template | Today's set also has `app.conf`, `bootnode`, `ephemery` (needs its managed release directory; ProfileCommentSpec excludes it), `hoodi`, `plataberget`, plus `multi-instance` until deleted. Overlaps the existing `chainspec/ProfileCommentSpec.scala` (NodeProfiles :24-35). Extend that spec rather than adding ProfileLoadSpec. |
| T038 | quickstart §1 grep; `sbt scalafmtAll` | Use the extended grep. CLAUDE.md says `formatAll`/`formatCheck`, not `scalafmtAll` alone. |
| T039 | `main` line 233; `showHelp` 139-231; `knownNetworks` | `main` :286 → `run` :291; `showHelp` **:191-284**; `setNetworkConfig` **:80-105**; `determineNetworkArg` :107-118. **`knownNetworks` is gone** (024 slice 3): `isChainKeyCandidate` :52-54 takes any valid registry key. **Parser hazard:** `--chain` must not match `--chain-registry-allow-shadow` (`AllowShadowFlag` :42, consumed in `run` :295 and `splitLauncherArgs` ~:329). |
| T040 | AppSpec "reflection pattern of lines 46-71" | Reflection helpers are now **AppSpec.scala:10-30**. |
| T041 | `fukuii.conf:6,11,14`, `keystore.conf:3`, `logging.conf:6`, `db.conf:4`, `network.conf:311` | fukuii.conf :6 (datadir), **:9 FUKUII_DATADIR**, :14 tmpdir, :17 node-key. keystore :3, logging :6, db :4 hold. IPC socket is **network.conf:381**. The Engine API JWT `<datadir>/jwt.hex` is also derived (network.conf:529; NodeBuilder :1837-1848). |
| T042 | `DatadirLayout` "default-derived path" test | Must treat `FUKUII_DATADIR` as explicit. In containers the legacy-adoption branch never fires, so every compose role needs an explicit datadir per role. |
| T043 | `fleet.chainKey`/`fleet.role`, `recordFleetIdentity`, `DatadirOwnedByOtherChain`; "024 extends it" | **Inverted by 024 slice 5 (DC-6, #2265).** `AppStateStorage.Keys.ChainSpecChainKey = "chain.spec.chainKey"`, `ChainSpecGenesisHash`, `ChainSpecForkSchedule` (AppStateStorage.scala ~:1525-1527) already exist, with `chainspec/DatadirChainRecord.scala`, `StdNode.checkDatadirChainRecord()` :397 (Phase -1, :105) and `recordDatadirChain()` :413 (after genesis, :141), and error `ChainSpecError.DatadirChainKeyMismatch` (ChainSpecError.scala:182). So T043 reduces to adding **role** to 024's record (`chain.spec.role`, or `fleet.role` written in the same batch). `fleet.chainKey` and `DatadirOwnedByOtherChain` are redundant. Keys object is now `AppStateStorage.scala:1465-1530` (not 621-655). |
| T044 | runbooks | `docs/runbooks/operating-modes.md`, `node-configuration.md`, `README.md` exist. "Datadir layout change in 0.12" needs a new version (tree is 0.14.20). |
| T045/T046 | `BaseNode.start()` `StdNode.scala:55-117`; `shutdown` 319-362; `engineApiBindsLast` | start **:96-214** (~40 steps; new ones: `checkDatadirChainRecord`, `checkHistoryAtStart`, `checkTlsAtStart`, `checkStratumJobsAtStart`, `startIdentityReload`, `startTuiFrames`, `StdNode.repairsAtStart(unified/hash)`, `recordDatadirChain`, `deriveHistoryRange`, `refuseRegularSyncWithNoStateOnTheGuard`, `startAllowlistReload`, `bindBranchHandOff`, `warnOnExposedNamespaces`, `startStratumJobs`, `startTuiUpdater`, `tuiStarted(...)`). Hive bind-order comment :143-198; `engineApiBindsLast` **:1456-1457**. Shutdown is `shutdown` :984 → `stopOnce` → `shutDownOnce` :1008, with steps for TLS reloader, stratum server/miners, TUI, discovery stop, miner, Engine API (:1032-1040), state recovery, discovery runtime, port forwarding, IPC, metrics, CloseDatabase. The StartStep enum and the role-matrix table need re-deriving. |
| T047 | `engineApiConfig` 956-963; consumers 997/1013/1024 | `engineApiConfig` **NodeBuilder.scala:1709-1716**. `bindInvalidChainReporter` **:1791**, `bindDesignatedHead` **:1807**, a **third consumer `bindBranchHandOff` :1825** (B-297), `engineApiJwtAuthenticator` **:1837** (forced at start, StdNode :100; creates `jwt.hex`), `maybeEngineApiServer` **:1850**. All check `enabled`, so the gate still works. Blocker: `DeploymentDerivation.errors` (:88-91) refuses a merged Engine API chain whose config has `engine-api.enabled=false` (`[EngineApiNotConfigured]`). A Sepolia replica configured that way is refused before NodeBuilder runs, so the validator must learn the role. |
| T048 | `startMining()` lines 209-213 | **:527-541**. Also gate stratum: `startStratumJobs` :589, `checkStratumJobsAtStart` (spec 031), and the stratum shutdown steps. |
| T049 | `RateLimitInformation` "line 33 pattern" | Encoder `given rateLimitInformation` **JsonRpcError.scala:21-22**, case class :32, `RateLimitError` :33-34. -32020..-32026 are still unused. **-32005 is now reused** for `StateBusy` (:94-95), `StateMoved` etc., which matters for T055's R1/-32026 reconciliation. |
| T050 | `handleRequest` 50-61; `JSONRpcControllerBuilder` NodeBuilder:894 | `handleRequest` **JsonRpcBaseController.scala:69-~110** (fold :97-99); builder **NodeBuilder.scala:1638**. New since: spec 030 identity rules (`identityRule` :65, `RpcNamespaceDenials` :88-92) and dashboard call stats (`observe`). The policy check must go inside that accounting and compose with per-identity `enabledApis`. |
| T051/T052 | JsonRpcControllerSpec, RpcBindOrderSpec | Both exist. |
| T053 | `EthSimulateService*`, `EthInfoService` | Exist. |
| T054/T055 | 018 `plan.md:251` | R1 is now **018 plan.md:1534** (Phase 5 Track R :1530). Still "planned only" (018 status), so the block holds. |
| T063 | `maybeEngineApiServer` 1024-1030; StdNode 256-267, 331-337 | **NodeBuilder :1850-~1865** (now with a TLS `tls = ()` hook registering on `tlsReloader`). StdNode start **:778-787**, shutdown step **:1032-1040**. `EngineApiHttpServer.stop()` :228 **terminates its dedicated ActorSystem** (:54-60), so a rebuilt server instance per unfence is mandatory and must re-register TLS. `stopSync` :246 holds. |
| T064 | `SyncProtocol.scala:37` "Start, no pause"; `BlockFetcherStopped` | `Start` **:47**; still no Pause/Resume (holds). `BlockFetcherStopped` **no longer exists**: the pipeline uses `PipelineComponentStopped(epoch, …)` / `RestartPipeline(epoch)` (:92-95; RegularSync.scala:54). SyncController is 4,285 lines. |
| T065 | — | Fenced start must also skip `bindBranchHandOff` and stratum. |
| T066 | `sendRawTransaction` line 229; `TxAdmission` object line 95 | **:245**; `object TxAdmission` **:103**. `eth_sendTransaction` and `personal_sendTransaction` go through `PersonalService.submitLocal` (:281; EthTxService doc :320). `JsonRpcControllerEthSpec` exists. |
| T067 | `JsonRpcHttpServer` route line 78 | `val route` **:94**. |
| T068 | `shutdown` line 319 | **:984** (`stopOnce`); `shutdownOnExit` :986 is what the hook calls (B-274/B-426). |
| T072 | `NodeJsonRpcHealthChecker.scala:118-124` | `blockNumberHasChanged` **:128-135** (`updateStatusHC` :69-76 still holds). |
| T079/T080 | EthTxService, TxAdmission | See T066. |
| T081 | `docs/adr/architecture/ARCH-0xx…` | **`docs/adr/architecture/` does not exist** (dirs: consensus, infrastructure, operations, protocols, testing, vm). Use INF-011 (after INF-010-chain-registry) or OPS-007 (after OPS-006). |
| T083 | `scalafmtAll` | Use `formatAll`/`formatCheck` per CLAUDE.md. |
| Checkpoint 2B | "eight `ready: true` bodies" | T019 starts 7 fukuii services by default (standby is profile `sc004`). |

## (C) Other docs

**plan.md**
- Technical Context: `JsonRpcHttpServer.scala:78-145` → route **:94-~150**. `:52-54` → **:68-71**. `InsecureJsonRpcHttpServer.scala:25-35` → **:22-34** (ServerLifecycle). `Metrics.scala:17-72` (class) is roughly **:17-95**. `AppStateStorage.Keys` "lines 621-655" → **:1465-1530**.
- Language: "Scala 3.9.0… spec 020 PR 3 landed" → the build is at **`-source:3.9`** (PR 6 #1717) and PR 7 has landed.
- Constitution I: `EngineApiHttpServer.scala:176-205` → `start` **:197**, `stop` **:228**, `stopSync` **:246**.
- Source tree: App `(264-271)` → 379-390. InstanceConfig `(29, 67)` → (30, 76-77). Config `(27)` → 29. NodeBuilder `(112)` → 114, `(956-963)` → 1709-1716, `(1299-1381)` → 2404-2534. StdNode `(121)` → 342, `(284)` → 804, `(319)` → 984. JsonRpcBaseController `(50-61)` → 69-110. EthTxService `89-94` → 96-101. Metrics `(79-142)`: see (A). metrics.conf `line 26` → 41. "runtime/ (122 lines)" → 142.
- §Sequencing: the PR 5 paragraph is moot. The NodeBuilder figures (`~969 (blockchainConfig, typedScheduler)` → :1770, already `using`; `implicit lazy val ioRuntime at 207, 1193, 1381` → **:260, :2294, :2497**; `myRejectionHandler at 65` → **:79**) no longer matter. Phase versions B=0.12 / C=0.13 / D=0.14 are past (tree is 0.14.20).
- Complexity row: `SyncProtocol.scala:37` → :47 (claim holds). `RegularSyncMetrics.scala:14-31` → :14-36+ (claim holds).
- Cross-spec note 2 (024): **stale.** `knownNetworks` is gone, and 024 shipped `chain.spec.*` identity first (see T043). Note 1: 018 R1 is plan.md:1534.
- R-4: `testing_*` `NodeBuilder.scala:1392-1404` → **:2514-2533** (constant `Testing` :1532-1536).

**research.md (outside §2)**
- §1: `IORuntime.global` is now **44 uses in 30 files** (was 31/24). The singleton `Config` import is **17 main files** (was 35). runtime/ is 142 lines.
- §3: `JsonRpcHttpServer.scala:84,182,199` → routes **:96-101**, `handleReadiness` :227, `handleHealthcheck` :244. `NodeJsonRpcHealthChecker.scala:92,106` → `healthCheck` **:102**, `readinessCheck` **:116**. `NodeBuilder.scala:135-139` (topic) → **:133-143**. `BlockImporter.scala:172` → publishes at **:2050/:2083/:2097**. `SubscriptionManager.scala:92-102` → **:92-105** (holds). `Config.scala:350-400` → `BlockchainsConfig` **:393-~540**. **"`App.knownNetworks` (`App.scala:18-28`) hardcoded; custom-chain failures swallowed" is no longer true** (024 slices 2-3: registry, fail-fast). "network-type eth in four files" → **five** (hoodi added). `StdSignedTransactionValidator.scala:87,382` → network-type checks at **:133, :179, :242**. `MESSConfig.scala:22` holds. `etc-chain.conf:248` → **:267**; `mordor-chain.conf:217` → **:228**. `ConfigValidator.scala:53-100` → **:57-81** (+ `registryErrors` :92).
- D-1: `EngineApiHttpServer.scala:56` → rationale comment **:33-60**. `NodeJsonRpcHealthChecker.scala:78-85` → **:80-86**. `JsonRpcHttpServer.scala:80-85` → **:96-101**. `198-213` → **:244-258**.
- D-2/D-3: `App.scala:32` (modifiers) → **:24**. `:71-92`/`:72-92` → **:80-105**. `:239-240` → **:309-310**. `utils/Config.scala:27` → :29.
- D-4: `fukuii.conf:11,14` → :14, :17; `network.conf:311` → :381; FUKUII_DATADIR (:9) is missing from the design.
- D-5: `AppStateStorage.scala:621-655` → :1465-1530. **024's `chain.spec.*` record supersedes `fleet.chainKey`.**
- D-6: `NodeBuilder.scala:1299-1381`, `:956-963`, `:997,1013,1024` → see T047. `StdNode.scala:55-117`, `:319-362`, `:75-108` → :96-214, :984-1100, :143-198. `JsonRpcBaseController.scala:50-61` → :69-110.
- D-7: `NodeBuilder.scala:1392-1404` → :2514-2533.
- D-8: `metrics.conf:5-9` → `enabled` :5, `port` :8 (holds).
- D-9: `EthTxService.scala:229` → :245.
- D-10: `JsonRpcError.scala:33,41` hold (:33-34, :41). `:52-64` → simulate codes **:56-64**. The -32005 family has grown.

**data-model.md**
- §4: `AppStateStorage.scala:621-655` → :1465-1530. `NodeBuilder.scala:1283-1289` (GenesisDataLoader) → **:2391-2395**; the `snap.heal.datadirCreated` write is in `blockchain/data/GenesisDataLoader.scala:460` (`markDatadirCreated`, AppStateStorage :703). The "024 extends `recordFleetIdentity`" paragraph is **inverted** (024 DC-6 shipped).
- §5: `fukuii.chain` "until 024 lands… knownNetworks" is stale (024 has landed). `fukuii.conf:6` holds; **add :9 `FUKUII_DATADIR`**. `ConfigValidator.scala:83` → **:251**; it does not check the metrics port. `fukuii.conf:17` (shutdown-timeout) → **:24**. "admin.interface validator warns" conflicts with BindPolicy (see T009).
- §6: collision check holds for -32020..-32026; -32005 now carries several state-read messages.
- §3 example `fukuii/v0.12.0`: cosmetic.

**contracts/admin-api.md**: `StdNode.scala:319-362` → **:984-1100**. `NodeBuilder.scala:1247-1249` (ShutdownHookBuilder hook) → **:2336-2362** (hook registered :2360-2362; it calls `shutdownOnExit`). §Security "unauthenticated, localhost": must state the BindPolicy/ListenerId stance (spec 030).

**contracts/role-matrix.md**: `StdNode.scala:55-117` → :96-214. The start-plan table misses Phase -1 checks, `bindBranchHandOff`, stratum, the allowlist/identity reloads, history, the datadir chain record and TUI phases. `JsonRpcBaseController.scala:50-61` → :69-110. `NodeJsonRpcHealthChecker.scala:69-76` **holds**. `rpc.health.no-update-duration-threshold` (network.conf:502), HTTP 8546 base (:305) and Engine 8551 (:525) hold. `SyncProtocol.Status` names hold. Mining row: add stratum (spec 031).

**quickstart.md**: §1 grep: extend it (see A). Expected-KEEP list: `CHANGELOG.md:18` is out of the grep's scope; `ops/barad-dur/README.md:12,161,214` holds. §AS2: `target/scala-3.9.0/...assembly.jar` is unverified. `fukuii runtime` expected exit 2 is fine via `deps.exit`. AS1 "0.10.17 datadir" and "pre-0.12 layout" are version-stale. §0 test command fine.

**spec.md**: :129-131 `Metrics.scala:95-105` (Bug 29 doc) → **:184-197**; "122 lines" → 142; "31 IORuntime.global sites" → 44. :133 `NodeJsonRpcHealthChecker.scala:106` → **:116-125** (claim "peers > 0" holds). :89 `pekko.conf` claim holds (bounded-mailbox :33-35). :7 Status says "Phase B start (after spec 020 PR 5)": moot.

## (D) Stale high-level claims

1. **Spec 020 PR 5 gating** (spec.md:7, plan §Sequencing/R-2/note 6, tasks T001 and header, research baseline table, alignment-review §3/§4): moot. PR 5a #1713, 5b #1714, PR 6 #1717 (`-source:3.9`) and PR 7 #1722 have landed. 020's own spec status line is stale too.
2. **"3,621 / 0 at 0.10.17"** (plan:50, spec:369, T002): the testEssential root count is now 7,219 per CLAUDE.md. Re-baseline.
3. **"0.10.17 datadir", "pre-0.12 layout", "Datadir layout change in 0.12", phase targets 0.12/0.13/0.14**: the tree is 0.14.20. Every version anchor needs a new target.
4. **`App.knownNetworks` / "until 024 lands"** (research §3, D-3; plan note 2; data-model §5; analysis F12): gone. 024 slices 1-6a landed (#2257-#2272); any valid registry key is a launcher word.
5. **First-start identity ownership** (D-5, data-model §4, T043, plan note 2): 024 DC-6 shipped `chain.spec.{chainKey,genesisHash,forkSchedule}` + `DatadirChainKeyMismatch`. 023 adds only the role.
6. **"9 built-in chains"** still holds (blockchains.conf:31-47; hoodi is in, so ETH-family files are five, not four). "Eight" appears only as Checkpoint 2B's health count (should be seven).
7. **Admin listener "localhost + WARN"** predates spec 030 (TLS, BindPolicy refusal, identity rules, OPS-005). The admin surface must join that model, and the harness's `0.0.0.0` RPC binds need `allow-insecure-bind`.
8. **Engine API off on followers** now collides with 024's `[EngineApiNotConfigured]` (DeploymentDerivation:88-91) and B-246's "on by default for merged chains". The validator needs to know the role.
9. **The runtime is not frozen**: B-339, B-794 and B-796 fixed and extended it after the spec was written (see the policy note in A).
10. Research §2.4 "no other test exercises FukuiiRuntime" is false (ConfigValidatorSpec:270; NodeStartupSpec's `startOrShutDown`).
11. 018 Track R R1 is still planned only (plan.md:1534), so US2's block holds.
