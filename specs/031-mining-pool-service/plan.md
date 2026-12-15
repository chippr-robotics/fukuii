# Implementation Plan: Mining Pool Service — Native Stratum, Solo Mining, Separate Rewards Service

**Branch**: per slice, named at `/speckit-tasks` (this plan: `ccr-47ee60a8-6fucqo`) | **Date**: 2026-11-30 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `specs/031-mining-pool-service/spec.md`; design input `research/design-input.md`.

**Scheduling**: Phase 0 (B-606) closed by the user on 2026-12-10 (`phase0-report.md` § Gate); `tasks.md` holds the
slices (backlog B-770..B-783). 031 is not the current plan: `.specify/feature.json` and CLAUDE.md's plan pointer are
deliberately unchanged.

## Summary

The work has three parts:

- **Phase 0:** prove that external mining software works against an unmodified fukuii.
- **R1, in the node:** stratum with both dialects on one port, a push-driven `JobManager` with its own job registry,
  per-coinbase templates for solo mining, share verification on a dedicated CPU budget, vardiff, abuse limits,
  per-worker statistics, and a durable event outbox served as the `pool` RPC namespace.
- **R2:** a separate `fukuii rewards` process with a ledger, maturity tracking, payout schemes and payouts. It reads
  only the event contract and standard RPC.

Three findings from planning research (`research.md`) shape the design:

1. The generator's prepared-block cache is take-once (R-02), so the pool keeps its own job registry.
2. The coinbase changes the executed state, so solo needs one template per (head, address). This is bounded and
   measured, with forge reviewing any shortcut (R-03).
3. Nothing pushes heads to mining today; `blockTopic` already does, and the JobManager subscribes to it (R-01).

## Technical Context

**Language/Version**: Scala 3.9 LTS on JDK 25.

**Primary Dependencies**: existing only.

- Pekko Streams `Tcp` (new usage, existing dependency).
- Pekko typed `Topic`.
- Cats Effect `IO` / dedicated `IORuntime`.
- RocksDB via `RocksDbDataSource`.
- Micrometer.
- spec 030 TLS.

No new library in R1. R2's optional Kafka bridge (S14) would add `kafka-clients`; it is deferred and justified then.

**Storage**:

- R1: a second RocksDB instance `<datadir>/pool-events` (R-11), separate from the chain DB.
- R2: its own RocksDB in the rewards datadir (R-18).

**Testing**:

- ScalaTest and ScalaCheck. The properties are difficulty/target conversion, scheme conservation and vardiff
  convergence.
- Pekko Streams TestKit for the TCP stage, with no `Thread.sleep` (constitution III).
- Golden vectors for Etchash shares: ECIP-1099 epochs either side of the activation.
- A contract fixture for events v1.
- IntegrationTest: a dev chain with a scripted stratum client.
- dev-node and Mordor runs per `quickstart.md`.

**Target Platform**: Linux server node, ETC and Mordor (and private ETC-rules chains). Never ETH-family chains.

**Project Type**: a feature inside the root node project, plus a subcommand in the same distribution (R2).

**Performance Goals**:

- Head to `notify` ≤ 1 s p99 (SC-003).
- 10k connections per node.
- ~2k shares/s verified on the light path with `threads = 2`. This is to be measured in S4 and is not assumed; the
  full-DAG mode exists for when the light path does not keep up.

**Constraints**:

- Share verification can never delay import or sync (FR-017, SC-005).
- No custody in R1.
- No broker in the node.
- No GPL code (FR-050).
- No ETH path changes (constitution I).

**Scale/Scope**:

- R1 ≈ 8 slices.
- R2 ≈ 4 core slices plus 2 optional.
- New packages `stratum/` and `rewards/`, plus small refactors in `consensus/pow`, `jsonrpc`, `tls`, `nodebuilder`.

## Constitution Check

*Gate: must pass before Phase 0 research. Re-checked after Phase 1 design (below).*

| Principle | Status | How |
|---|---|---|
| I Consensus determinism | **PASS with reviews** | No consensus rule changes. Touch points: templates via `generateBlock` (proposer–import parity), the `EthashCacheProvider` refactor of the seal validator (no behaviour change, existing specs unchanged), and reward reads in R2 via `BlockRewardCalculator`. forge reviews S1, S2, S4 and S10. ETC-only: startup refuses stratum on ETH chains (FR-013) |
| II Spec-driven | PASS | spec → this plan → tasks. The three clarifications are resolved as planning defaults (research R-22) and recorded in the spec |
| III Test discipline | PASS | Deterministic stream tests, golden PoW vectors, property tests, contract fixtures, quickstart runs. Coverage ≥ 70% holds per slice |
| IV Scala 3 style | PASS | Normal rules; `formatAll` and `formatCheck` per slice |
| V Quality gates | PASS | `sbt pp` + `formatCheck` per PR. R1 release gate: quickstart Q1–Q12 on dev-node and Mordor |
| VI Security | **PASS with justification** | A public plaintext TCP listener is new attack surface. It is mitigated by opt-in (`enabled = false`), `BindPolicy` refusal without TLS unless `allow-plaintext-public` (R-14), a bounded verification pool, abuse limits, no root/`ipset`, `pool` as a sensitive namespace, and no keys in the node. Payout keys live only in the R2 process (FR-038) |
| VII Versioning / ADR | PASS | The events contract is versioned (`contracts/events-v1.md`). An ADR records "stratum in node, rewards out of node" when S3 lands |
| VIII Backlog | PASS | B-606 (Phase 0), B-607 (this spec). `/speckit-tasks` adds one backlog item per slice |

## Project Structure

### Documentation (this feature)

```text
specs/031-mining-pool-service/
├── spec.md
├── plan.md                  # this file
├── research.md              # R-01..R-24
├── data-model.md
├── quickstart.md            # Phase 0 + R1 + R2 validation
├── contracts/
│   ├── stratum.md           # wire protocol, both dialects
│   ├── events-v1.md         # node → rewards contract
│   ├── pool-rpc.md          # pool_* and admin_* additions
│   ├── config.md            # fukuii.mining.stratum, rewards.conf
│   └── observability.md     # metrics, TUI Mining view, alerts, actions, Grafana dashboards
├── research/design-input.md
├── phase0-report.md         # written by B-606
└── checklists/requirements.md
```

### Source Code (repository root)

```text
src/main/scala/com/chipprbots/ethereum/
├── consensus/pow/
│   ├── EthashCacheProvider.scala        # S1: shared light caches (from EthashBlockHeaderValidator.validateSeal)
│   ├── EthashDatasetProvider.scala      # S1: shared full DAG, current + next epoch
│   └── validators/EthashBlockHeaderValidator.scala   # S1: uses the provider (no behaviour change)
├── stratum/                              # R1
│   ├── StratumConfig.scala               # S3
│   ├── StratumServer.scala               # S3: Tcp bind/bindWithTls, per-connection flow
│   ├── protocol/
│   │   ├── Dialect.scala                 # S3: detection (R-07)
│   │   ├── EthProxyCodec.scala           # S3
│   │   └── Es1Codec.scala                # S5
│   ├── Session.scala                     # S3/S5: state machine, extranonce
│   ├── job/
│   │   ├── JobManager.scala              # S2: blockTopic subscriber, registry, recommit
│   │   └── TemplateCache.scala           # S2: (head, coinbase) templates, solo cap
│   ├── share/
│   │   ├── ShareValidator.scala          # S4: light/full, dedicated IORuntime
│   │   ├── Difficulty.scala              # S4: units (R-08)
│   │   └── Vardiff.scala                 # S4
│   ├── AbusePolicy.scala                 # S6
│   ├── WorkerStats.scala                 # S6
│   ├── FoundBlockTracker.scala           # S7
│   ├── events/
│   │   ├── PoolEvent.scala               # S7: ADT + v1 codec
│   │   ├── EventOutbox.scala             # S7: RocksDB instance, group commit
│   │   └── PoolEventsPublisher.scala     # S7: Topic + WS subscription
│   └── StratumMetrics.scala              # S3..S7: each slice adds its metrics (FR-067)
├── jsonrpc/
│   ├── PoolService.scala                 # S7
│   ├── PoolJsonMethodsImplicits.scala    # S7
│   ├── JsonRpcController.scala           # S7: handlePoolRequest
│   └── server/http/JsonRpcWsServer.scala # S7: pool_subscribe interception
├── tls/TlsProfile.scala, TlsConfig.scala, BindPolicy.scala   # S3: ListenerId.Stratum
├── nodebuilder/NodeBuilder.scala         # S2/S3/S7: wiring, Apis.Pool
├── console/
│   ├── TuiView.scala                     # S8: Mining view, key 0, ETC only
│   ├── panels/StratumPanels.scala        # S8: listeners, job, shares, verification, workers, blocks, abuse, outbox
│   ├── panels/MiningPanel.scala          # S8: Overview stratum row
│   ├── Alerts.scala, AlertThresholds.scala   # S8: stratum alerts + health-bar checks
│   └── ops/StratumActions.scala          # S8: ban/unban/kick/drain/resume
└── rewards/                              # R2, run as `fukuii rewards`
    ├── Rewards.scala, RewardsConfig.scala          # S9
    ├── ingest/EventConsumer.scala                  # S9: pool_events + pool_subscribe, cursors
    ├── store/LedgerStore.scala                     # S9: RocksDB (R-18)
    ├── lifecycle/BlockLifecycle.scala              # S10
    ├── scheme/{PayoutScheme, Pplns, Pps, Fpps, Prop}.scala   # S11
    └── payout/{Payer, Signer, LocalKeystoreSigner, RemoteSigner}.scala  # S12
src/main/resources/conf/base/mining.conf  # S3: stratum block
src/main/resources/conf/base/tui.conf     # S8: stratum alert thresholds
ops/grafana/ETC Mining/fukuii-stratum.json, fukuii-pool-rewards.json          # S8, S12
ops/barad-dur/grafana/dashboards/ETC Mining/ (mirror)                          # S8, S12
src/test/.../metrics/ExposedMetricNames + GrafanaDashboardMetricNamesSpec      # S8, S12: covers both registries
src/main/resources/conf/rewards.conf      # S9
docs/runbooks/stratum.md, docs/runbooks/rewards.md   # S8, S12
changelog.d/<B-id>.added.md               # per slice
```

**Structure Decision**: R1 lives in the root node project under a new top-level `stratum` package, next to `faucet`.
It is not under `consensus/pow`, because most of it is transport and accounting. The consensus-touching pieces are
the providers and templates, and they stay in `consensus/pow`. R2 is a `rewards` package launched through `App.scala`
as a subcommand, like `faucet` (R-17): one jar, a separate process, no new sbt project.

## Delivery slices

Each slice is a PR to `staging` with its own backlog item, `sbt pp` + `formatCheck`, and the listed reviewers.

| Slice | Content | Depends on | Reviewers | Exit |
|---|---|---|---|---|
| **P0** | Phase 0 runs and `phase0-report.md` (B-606) | — | eye; forge on findings | Gate recorded in spec status |
| S1 | `EthashCacheProvider` (two epochs, cache built outside the CAS), `EthashDatasetProvider` (current + next epoch) | P0 | **forge**, vault (DAG files) | Seal validator specs unchanged; golden Etchash vectors across ECIP-1099 |
| S2 | `JobManager` on `blockTopic` + recommit; own job registry; `TemplateCache` per (head, coinbase) with cap; `eth_getWork` unchanged | S1 | **forge** (parity, R-03), loom/pekko style | Head→job latency and per-coinbase build time measured on Mordor |
| S3 | `StratumServer` (Tcp, framing, TLS, `BindPolicy` row), EthProxy codec, config + `ConfigValidator`, sessions, `StratumMetrics` with the listener/session/job metrics of `contracts/observability.md` | S2 | **flow**, conduit, prism (security lens) | Q1, Q8; EthProxy miner mines a dev chain through it |
| S4 | `ShareValidator` (light/full, dedicated runtime, busy), difficulty units, vardiff, verified block submission | S3 | **forge** (PoW check), flow | Q5, Q6, Q7; measured shares/s/thread recorded |
| S5 | ES/1.0.0 codec: subscribe/authorize/extranonce/set_difficulty/notify/submit | S4 | conduit, herald (interop habits) | Q2 with a NiceHash-dialect client |
| S6 | Solo mode end-to-end (login → coinbase), abuse policy, worker stats, `admin_stratumBan/Unban` | S5 | prism (security), conduit | Q4, Q10 |
| S7 | Event outbox (RocksDB), `FoundBlockTracker`, `pool` namespace, `pool_subscribe`, contract fixture | S6 | **vault**, conduit | Q9 |
| S8 | **Operations**: TUI Mining view (key `0`, ETC only) with worker detail, Overview stratum row, alerts + health-bar checks, Ops actions (ban/unban/kick/drain/resume), Grafana `ETC Mining/fukuii-stratum.json` (+ barad-dur mirror), `console-ui.md` rows, runbook `docs/runbooks/stratum.md` (farm failover, ASIC/NiceHash sizing), changelog | S7 | **prism** (owns `console/`), conduit (actions → admin RPC), crier (release note) | Golden frames S/M/L × both glyph sets; `GrafanaDashboardMetricNamesSpec` green; Q13–Q15; **R1 release gate**: Q1–Q15 incl. Q11 ASIC + NiceHash on Mordor |
| S9 | `fukuii rewards` skeleton, config, event consumer with cursors, ledger store | S7 | vault, conduit | Q24 |
| S10 | Block lifecycle (immature/mature/reversed, uncle), reward reads via `BlockRewardCalculator` + receipts | S9 | **forge** (reward amounts, Olympia fees) | Q21 |
| S11 | Schemes PPLNS/PPS/FPPS/PROP, fee, reserve floor, reference calculator | S10 | forge (FPPS fee basis), prism | Q20, Q22 |
| S12 | Payer + signer interface (local keystore, remote), reconciliation, rewards `/metrics` listener (`ListenerId.RewardsMetrics`), Grafana `ETC Mining/fukuii-pool-rewards.json`, runbook `rewards.md` | S11 | prism (security), vault, conduit (listener/TLS) | Rewards registry in `ExposedMetricNames`; Q25; **R2 release gate**: Q20–Q25 on Mordor |
| S13 (opt.) | Multisend contract settlement | S12 | contract audit | — |
| S14 (opt.) | Kafka bridge in `fukuii rewards` | S12 | marshal (dependency) | — |

Critical path: P0 → S1 → S2 → S3 → S4 → S5 → S6 → S7 → S8 (R1). R2 (S9→S12) can start once S7's contract fixture is
merged, in parallel with S8.

## Risks

| Risk | Mitigation |
|---|---|
| Per-coinbase template cost makes a public solo endpoint slow (R-03) | Cap per head; measure in S2; fallback of a pool template first then switch; forge decides any shortcut |
| Light-path verification can't keep up with NiceHash share rates | Vardiff targets 5 s per session; full-DAG mode; busy back-pressure; measured in S4 |
| Public port DoS reaches import | Dedicated runtime + bounded queue; Q7 flood test is an exit criterion |
| Epoch boundary breaks in-flight jobs | Providers hold current + next epoch; golden vectors across the boundary |
| Phase 0 finds getwork/submit defects | Gate holds R1; defects filed; fixes land before S2 |
| Operators run the service blind, or dashboards drift from the code | Observability is a contract (FR-060..067); each slice ships its metrics; the dashboard metric-name test fails the build on drift |
| ETC deep reorg after maturity (2020 history) | Maturity is a documented risk setting; credits only, no clawback after payout; runbook states it |

## Complexity Tracking

| Violation | Why Needed | Simpler Alternative Rejected Because |
|---|---|---|
| Second RocksDB instance in the node (no precedent) | Durable, restart-safe event positions separate from chain storage (FR-022) | A chain-DB column family couples pool load to the chain DB; an append-only file needs custom recovery |
| New public plaintext listener type | ASIC firmware largely cannot do TLS | TLS-only would exclude the primary users (SC-002); the opt-out is explicit and logged |

## Post-design Constitution re-check

Re-run after Phase 1: **PASS**. The design adds no consensus rule, no ETH-path change and no new library in R1. The
two Complexity Tracking items are justified above. Consensus-adjacent slices (S1, S2, S4, S10) carry a mandatory
forge review.
