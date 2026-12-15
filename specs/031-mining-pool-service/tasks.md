---
description: "Task list for spec 031, mining pool service (R1 in the node, R2 rewards sidecar)"
---

# Tasks: Mining Pool Service — Native Stratum, Solo Mining, Separate Rewards Service

**Input**: `specs/031-mining-pool-service/` — `plan.md` (slices S1–S14), `spec.md` (US0–US6, FR-001..067),
`research.md` (R-01..R-24), `data-model.md`, `contracts/` (stratum, config, pool-rpc, events-v1, observability),
`quickstart.md` (Q1–Q25).

**Gate**: Phase 0 (B-606) is closed. The user ruled on 2026-12-10 that P0-2's miner half, which passed on Mordor
(an Etchash ASIC through open-etc-pool `5cdbe2c` to an unmodified fukuii v0.14.0, 241 blocks imported), is enough,
and waived P0-3 (24 h across an epoch boundary). The epoch-boundary risk P0-3 covered is carried by S1's golden
vectors (T006) and S4's boundary test (T041).

**Tests**: requested. The spec's acceptance scenarios, the constitution (Principle III) and the plan's Testing section
ask for deterministic stream tests, golden PoW vectors, property tests and a contract fixture, so test tasks are
included and come before the code they cover.

**Organization**: one phase per plan slice. Each slice is one PR to `staging`, with its own backlog row, its own gate
(`sbt pp` + `sbt formatCheck` + the slice's tests and quickstart rows) and its reviewer chain. Slices map to user
stories: S1–S2 are foundational (no story label), S3–S5 deliver US1, S6 delivers US2 and US3, S7 US4, S8 US6, S9–S12
US5 (and US6's rewards dashboard).

## Format: `[ID] [P?] [Story] Description`

- **[P]**: can run in parallel (different files, no dependency on an unfinished task).
- **[Story]**: the user story a task serves (US1–US6), on story phases only.

## Paths

`M` = `src/main/scala/com/chipprbots/ethereum`, `T` = `src/test/scala/com/chipprbots/ethereum`,
`IT` = `src/it/scala/com/chipprbots/ethereum`, `R` = `src/main/resources/conf`.

## Rules every slice keeps

- **ETC only.** Nothing here runs on an ETH-family chain: ETC code paths use `forBlock()`, never `forTimestamp()`
  (CLAUDE.md "Do not mix these code paths"). FR-013's refusal is tested in S3.
- **No GPL code (FR-050).** open-etc-pool is a behavioural reference only; write from `contracts/stratum.md` and the
  public protocol documents.
- **Consensus-change protocol** (`.claude/agent-protocols/consensus-change-protocol.md`) for S1, S2, S4, S10: forge
  reviews before the PR is opened, and again on the diff.
- **Proposer–import parity** (`.claude/agent-protocols/proposer-import-parity.md`) for every template build: go
  through `PoWBlockGenerator.generateBlock`, never a pool-side header builder.
- **Constitution III**: no `Thread.sleep` in tests; Pekko Streams TestKit probes and controllable clocks instead.
- **Metrics in the same PR (FR-067)**: a slice that adds a capability adds its `StratumMetrics` rows from
  `contracts/observability.md` in the same PR.
- **Changelog**: each slice adds `changelog.d/<B-id>.added.md`.
- **Backlog**: claim the slice's row before starting (`backlog.py claim`), heartbeat daily, `done --pr N` on merge.
- **Builds on dev-node**: sbt runs alone (no node or long import beside it), under
  `flock /home/dontpanic/work/.sbt.lock`.

## Live validation on Mordor (every slice from S1 to S8)

Each R1 slice ends with a short live window that points the lab Etchash ASIC (an iPollo on the dev-node LAN,
cgminer API on port 4028 with write access) at a fukuii build of the slice's branch on Mordor. The kit lives on
dev-node in `~/work/p0-mordor/` (the Phase 0 node, Redis and pool units, the mining-window script and its log), not in
this repository, because the LAN address and the reward address are the operator's.

The window rules, which the user set on 2026-12-10:

1. **≤ 1 hour**, and stop as soon as the slice's pass criteria are met. The ASIC is about 12× Mordor's difficulty, so
   it wins most Mordor blocks while it runs; a short window keeps Mordor's difficulty excursion small.
2. Coinbase / login address: the user's own address recorded in the kit (rewards go to an address the user controls).
3. Record the miner's pool list first. Point it at the slice's endpoint with cgminer `addpool` + `switchpool`, then at
   the end `switchpool` back to the original pool and `removepool` ours, and log the final pool list. **The miner must
   end on its original pool even when the run fails.**
4. Log per minute: miner hashrate, accepted, rejected, hardware errors, stale; node head; and at the end the blocks in
   the window whose coinbase is the login address.
5. Ask the user before each window (a miner API write and a Mordor footprint).

---

## Phase 1: Setup

**Purpose**: the package skeleton and the slice backlog rows, so S1 can start.

- [x] T001 Add one backlog row per slice (S1–S12, plus S13 and S14 as P3 optional) with `python3 -I scripts/backlog/backlog.py add --spec specs/031-mining-pool-service --area mining --depends-on <previous slice>`; title each `Spec 031 S<n>: <content from plan.md § Delivery slices>`, and record the ids in the table at the end of this file and in B-607's note
- [x] T002 Update the spec lifecycle: `spec.md` status line (stays `Planned` until S1's code lands, then `Active`) with the Phase 0 gate ruling (2026-12-10), `phase0-report.md` rows for P0-2's miner half (passed) and P0-3 (waived by the user), `plan.md` § Scheduling, then regenerate `specs/README.md` with `python3 -I scripts/specs/index.py`
- [ ] T003 [P] Create the `stratum` package skeleton per plan.md § Source Code: empty `package.scala` in `M/stratum/`, `M/stratum/protocol/`, `M/stratum/job/`, `M/stratum/share/`, `M/stratum/events/`, and the test mirror `T/stratum/`

---

## Phase 2: Foundational — S1 Ethash providers (blocks every R1 slice)

**Goal**: one shared light-cache provider and one full-DAG provider, used by the seal validator (no behaviour change)
and later by share verification. **Reviewers**: forge (mandatory, before and after), vault (DAG files).
**Exit**: the existing seal-validator and Ethash specs pass unchanged; golden Etchash vectors pass on both sides of
the ECIP-1099 activation and across an epoch boundary.

### Tests for S1

- [ ] T004 [P] Write `T/consensus/pow/EthashCacheProviderSpec.scala`: two epochs held, a third evicts the oldest; concurrent first callers for one epoch build the cache once (count `makeCache` calls through an injected builder); the returned cache equals `EthashUtils.makeCache` for the epoch
- [ ] T005 [P] Write `T/consensus/pow/EthashDatasetProviderSpec.scala`: holds the current and the next epoch; a lookup for the previous epoch after the boundary is still served until the next rotation; files are created and removed only under the configured DAG dir (use a temp dir)
- [ ] T006 [P] Add golden Etchash vectors in `T/consensus/pow/EtchashGoldenVectorsSpec.scala`: for Mordor and ETC mainnet blocks just before and after the ECIP-1099 activation, and just before and after an epoch boundary, the seed hash, mix digest and result from `hashimotoLight` equal the values recorded from core-geth for those headers (record the source block numbers in the spec file)

### Implementation for S1

- [ ] T007 Ask forge for the S1 impact analysis (light-cache move out of `validateSeal`, CAS behaviour, ECIP-1099 epoch length) and record it in the PR description before editing
- [ ] T008 Implement `M/consensus/pow/EthashCacheProvider.scala`: a two-epoch cache keyed by epoch with the ECIP-1099 epoch length from the blockchain config; `makeCache` runs outside the atomic update, and a racing loser discards its result (R-04)
- [ ] T009 Refactor `M/consensus/pow/validators/EthashBlockHeaderValidator.scala` to take the cache from `EthashCacheProvider` instead of its private `getPowCacheData`, with no other change; wire one provider instance in `M/nodebuilder/NodeBuilder.scala`
- [ ] T010 Implement `M/consensus/pow/EthashDatasetProvider.scala` over the existing `EthashDagFile` / `MappedDag`, holding the current and next epoch; generate the next epoch's DAG in the background when the head is within the configured number of blocks of the boundary; never delete the file of an epoch still held
- [ ] T011 Run `./scripts/fukuii-test only "*Ethash*"` and `./scripts/fukuii-test only "*BlockHeaderValidator*"`; both must pass with no spec edited
- [ ] T012 S1 live window (rules above): build the S1 branch (`sbt dist`), run it in place of the v0.14.0 jar on the kit's Mordor node with the open-etc-pool proxy (stratum does not exist yet), mine ≤ 15 min. Pass: every block the ASIC finds is imported by the S1 build, no seal-validation errors in the log; miner back on its original pool
- [ ] T013 Forge review of the S1 diff, then PR to `staging` (`Backlog: B-770`), `sbt pp` + `sbt formatCheck` green

**Checkpoint**: S1 merged; validator unchanged in behaviour, providers ready for S2 and S4.

---

## Phase 3: Foundational — S2 JobManager and templates (blocks every stratum slice)

**Goal**: push-driven jobs on `blockTopic`, the pool's own job registry, per-(head, coinbase) templates with a cap;
`eth_getWork` unchanged. **Reviewers**: forge (parity, R-03, mandatory), loom (Pekko typed style).
**Exit**: head-to-job latency and per-coinbase build time measured on Mordor and recorded in the PR.

### Tests for S2

- [ ] T014 [P] Write `T/stratum/job/JobManagerSpec.scala`: a `NewBlockImported(head = true)` on the topic produces exactly one clean job for the pool coinbase; a recommit tick with a changed txpool produces a non-clean job on the same head; a non-head import produces none; jobs older than `stale-threshold` heads are dropped and their lookup returns stale
- [ ] T015 [P] Write `T/stratum/job/TemplateCacheSpec.scala`: the first request for (head, coinbase) builds once and later requests share it; the cap `solo.max-coinbases` refuses the cap+1th distinct coinbase on a head and resets on the next head; a template's state root differs between two coinbases (R-03, no re-labelling)
- [ ] T016 [P] Write a parity test `T/stratum/job/TemplateParitySpec.scala`: a block sealed from a JobManager template imports through the normal import path with the same state root, receipts root and header fields as import computes (proposer–import parity)
- [ ] T017 [P] Write `T/jsonrpc/EthGetWorkUnchangedSpec.scala` (or extend the existing `EthMiningService` spec): `eth_getWork` / `eth_submitWork` results and the prepared-work cache's semantics (non-destructive `getPrepared` since B-625/B-637) are identical with and without a running JobManager

### Implementation for S2

- [ ] T018 Ask forge for the S2 impact analysis (template source, R-03 per-coinbase cost, any shortcut — the default assumes none is safe) and record it before editing
- [ ] T019 Implement `M/stratum/job/Job.scala` per data-model.md § Job (jobId = head generation + counter, sealHash, seedHash via `EthashUtils.seed(height, ecip1099Block)`, networkTarget, the `PendingBlock`, issuedAt, clean)
- [ ] T020 Implement `M/stratum/job/TemplateCache.scala`: lazy per-(head, coinbase) builds through `SettledHeadBuild` and `PoWBlockGenerator.generateBlock(parent, txs, coinbase, ommers, None)` on a bounded build pool, each kept as its `PendingBlock`, the per-head coinbase cap, and the `stratum_template_build_seconds{kind}` / `stratum_solo_coinbases{bound}` metrics
- [ ] T021 Implement `M/stratum/job/JobManager.scala` as a Pekko typed actor subscribed to `blockTopic` (`NodeBuilder` `Topic[NewBlockImported]`), with the `mining.recommit-interval` rebuild, its own `jobId → Job` registry (not `getPrepared`, R-02), issuing nothing while the node is syncing or behind the head, and `stratum_jobs_total{clean}`
- [ ] T022 Create `M/stratum/StratumMetrics.scala` with the S2 rows of `contracts/observability.md` (the file grows in later slices)
- [ ] T023 Wire the JobManager in `M/nodebuilder/NodeBuilder.scala` only when `fukuii.mining.stratum.enabled = true` (config key added in S3; until then gated off by a private flag so S2 ships dark)
- [ ] T024 Run `./scripts/fukuii-test only "*JobManager*"`, `"*TemplateCache*"`, `"*TemplateParity*"`, `"*EthMiningService*"`
- [ ] T025 S2 measurement on the kit's Mordor node (no miner needed): enable the dark JobManager, log head-import → job-issued latency and per-coinbase build time for 1 h of heads with 1, 8 and 64 coinbases; record p50/p99 in the PR. If the 64-coinbase p99 exceeds 1 s, raise R-03's fallback (pool template first, switch with `clean = false`) with forge before S3
- [ ] T026 S2 live window: as T012 with the S2 build behind open-etc-pool, ≤ 15 min. Pass: blocks imported, `eth_getWork` behaviour seen by the proxy unchanged, no errors; miner restored
- [ ] T027 Forge review of the diff, loom style review, then PR to `staging`

**Checkpoint**: jobs exist and are measured; stratum can be built on them.

---

## Phase 4: User Story 1 — S3 Stratum server, EthProxy dialect (Priority: P1) 🎯 MVP start

**Goal**: a TCP (and TLS) stratum listener serving the EthProxy dialect, off by default, refused on ETH chains.
**Independent test**: an EthProxy miner mines a dev chain through fukuii's own stratum port with no proxy.
**Reviewers**: flow (stream graph), conduit, prism (security lens). **Exit**: Q1, Q8; the ASIC mines through it.

### Tests for S3

- [ ] T028 [P] [US1] Write `T/stratum/StratumConfigSpec.scala`: the defaults of `contracts/config.md` parse; bounds are validated (min ≤ initial ≤ max, extranonce-bytes ∈ {2, 3}, threads ≥ 1, queue ≥ 1); `enabled = true` on an ETH-family chain is a startup error naming stratum (FR-013, Q1)
- [ ] T029 [P] [US1] Write `T/stratum/protocol/EthProxyCodecSpec.scala`: each request and response shape of `contracts/stratum.md` § EthProxy round-trips; `address.worker` and the `worker` field both parse; malformed JSON, oversize lines and unknown methods map to error -1 / 20
- [ ] T030 [P] [US1] Write `T/stratum/StratumServerSpec.scala` with Pekko Streams TestKit (no sleeps): framing at 4 KiB, idle timeout closes, max-connections and per-IP limits refuse with `stratum_connections_total{outcome}`, a new job is pushed to every authorized session as the EthProxy push form
- [ ] T031 [P] [US1] Extend the bind-policy tests (`T/tls/BindPolicySpec.scala` or its current home): a non-loopback plaintext stratum bind is refused unless `allow-plaintext-public = true`, which logs a warning; a TLS bind is accepted (Q8)

### Implementation for S3

- [ ] T032 [US1] Add the `fukuii.mining.stratum` block of `contracts/config.md` to `R/base/mining.conf` (enabled = false) and implement `M/stratum/StratumConfig.scala` following the `MiningConfig` pattern
- [ ] T033 [US1] Add the stratum checks to `M/ConfigValidator.scala`: `checkPortClash` for every listener, the bounds of T028, and the ETH-chain refusal
- [ ] T034 [US1] Add `ListenerId.Stratum` to `M/tls/TlsProfile.scala`, a `TlsConfig.stratum` resolver in `M/tls/TlsConfig.scala`, `TlsReloader` registration and a `BindPolicy` row in `M/tls/BindPolicy.scala` with the `allow-plaintext-public` opt-out (R-14)
- [ ] T035 [US1] Implement `M/stratum/protocol/Dialect.scala` (first-message detection, R-07) and `M/stratum/protocol/EthProxyCodec.scala`
- [ ] T036 [US1] Implement `M/stratum/Session.scala`: the state machine of data-model.md § Session (Connected → Authorized → Closed for EthProxy), login validation (20-byte address, checksum accepted not required, worker `[A-Za-z0-9._-]{1,32}`), error codes 24 and -1 with their close rules
- [ ] T037 [US1] Implement `M/stratum/StratumServer.scala`: `Tcp().bind` / `Tcp().bindWithTls` (`TlsServerEngine.newEngine`), per-connection `Framing.delimiter` → decode → session → encode, idle timeout, outstanding-response cap, connection limits; subscribe sessions to JobManager jobs
- [ ] T038 [US1] Add the S3 metrics (`stratum_listener_up`, `stratum_sessions`, `stratum_connections_total`, `stratum_job_latency_seconds`; the job-latency row of `contracts/observability.md` was deferred from S2 to here, as it is measured to a session) to `M/stratum/StratumMetrics.scala`; wire the server in `M/nodebuilder/NodeBuilder.scala` behind `enabled`, and drop S2's private flag
- [ ] T039 [US1] Until S4 lands, `eth_submitWork` over stratum forwards a solution only after the existing full seal check used by import (no unverified `MinedBlock`, R-05); shares below the network target are answered `true` but not counted (S4 adds counting)
- [ ] T040 [US1] Run Q1 and Q8 from quickstart.md on dev-node with a dev chain; then the S3 live window: the ASIC pointed **directly** at the S3 build's stratum port on Mordor (no proxy), coinbase = the kit's address, ≤ 30 min. Pass: the miner authorizes, receives a job within 1 s of each head, its blocks are imported with the login address as coinbase; miner restored. flow, conduit and prism reviews, then PR

**Checkpoint**: an unmodified ASIC mines solo against fukuii with no intermediate software (the EthProxy half of SC-002).

---

## Phase 5: User Story 1 — S4 Share verification and vardiff (Priority: P1)

**Goal**: every share verified on a dedicated CPU budget, difficulty units, vardiff, verified block submission.
**Independent test**: Q5, Q6, Q7. **Reviewers**: forge (PoW check, mandatory), flow. **Exit**: Q5–Q7 pass; measured
shares/s/thread recorded in the PR.

### Tests for S4

- [ ] T041 [P] [US1] Write `T/stratum/share/ShareValidatorSpec.scala`: accepted, stale (job gone), duplicate (`(jobId, fullNonce)`), low-difficulty, bad mix (EthProxy), each with its code from `contracts/stratum.md`; a share for a job issued before an epoch boundary and submitted after it is verified against its own job's epoch; light and full-DAG modes agree on the golden vectors of T006
- [ ] T042 [P] [US1] Write `T/stratum/share/DifficultySpec.scala` as ScalaCheck properties: target = ⌊2²⁵⁶ / difficulty⌋ and back; ES1 units (`diff1Target = 0x00000000ffff` followed by 52 zero hex digits) round-trip within one unit (R-08)
- [ ] T043 [P] [US1] Write `T/stratum/share/VardiffSpec.scala` as properties: a miner at 10× the target rate converges to the target interval within 5 retargets; changes apply only to jobs issued after the retarget; clamped to [min, max] (Q5)
- [ ] T044 [P] [US1] Write a flood test `T/stratum/share/VerificationBudgetSpec.scala`: with the queue full, extra shares get error 26 busy and `stratum_shares_total{outcome="busy"}`; the verification runtime's threads are distinct from the import and sync dispatchers

### Implementation for S4

- [ ] T045 [US1] Ask forge for the S4 impact analysis (verification before `SyncProtocol.MinedBlock`, R-05; full-DAG use) and record it
- [ ] T046 [US1] Implement `M/stratum/share/Difficulty.scala` (units, R-08) and `M/stratum/share/Vardiff.scala` (R-10: `target-share-interval`, `retarget-shares`, `retarget-time`)
- [ ] T047 [US1] Implement `M/stratum/share/ShareValidator.scala` on a dedicated bounded `IORuntime` modelled on the discovery runtime (`DiscoveryRuntime`, see `M/nodebuilder/NodeBuilder.scala`), using `EthashCacheProvider` (light) or `EthashDatasetProvider` (full-DAG), with the bounded queue and busy answer (R-04)
- [ ] T048 [US1] Submit a share meeting the network target as a block only after hashimoto result ≤ network target and the recomputed mix digest match (R-05); count it as an accepted share as well; add `stratum_shares_total`, `stratum_share_difficulty_total`, `stratum_verify_seconds`, `stratum_verify_queue`, `stratum_blocks_found_total`
- [ ] T049 [US1] Replace T039's interim path with the validator; apply vardiff per session in `M/stratum/Session.scala` so the EthProxy `shareTarget` is the session's
- [ ] T050 [US1] Run Q5, Q6, Q7 on dev-node; measure verified shares/s per thread in light and full-DAG modes and record it in the PR
- [ ] T051 [US1] S4 live window, ≤ 30 min: ASIC direct to the S4 build on Mordor. Pass: shares accepted with a vardiff difficulty that settles near the 5 s interval (log the session difficulty), 0 busy, blocks imported with the login coinbase, `stratum_verify_seconds` p99 recorded; miner restored. forge review, flow review, PR

**Checkpoint**: shares are verified and counted; the node is protected from share floods.

---

## Phase 6: User Story 1 — S5 EthereumStratum/1.0.0 (NiceHash) dialect (Priority: P1)

**Goal**: the ES1 dialect on the same port. **Independent test**: Q2 with a NiceHash-dialect client.
**Reviewers**: conduit, herald (interop habits). **Exit**: Q2; the second half of SC-002 (a NiceHash rental, Q11,
is the R1 release gate in S8).

- [x] T052 [P] [US1] Write `T/stratum/protocol/Es1CodecSpec.scala`: subscribe (unknown version → error 20 and close), extranonce.subscribe, authorize with `d=` and `solo` options, `set_difficulty` before the first `notify` and before any job whose difficulty changed, notify with the clean flag, submit with exactly `8 − len(extranonce)` nonce bytes (wrong length → -1)
- [x] T053 [P] [US1] Write `T/stratum/Es1SessionSpec.scala`: extranonces unique among live sessions (2 and 3 bytes), the full nonce is extranonce ‖ minernonce with the extranonce high-order, `set_extranonce` only to sessions that subscribed for it
- [x] T054 [US1] Implement `M/stratum/protocol/Es1Codec.scala` and the ES1 states in `M/stratum/Session.scala` (Connected → Subscribed → Authorized), with the extranonce allocator
- [x] T055 [US1] Add a scripted ES1 client for tests and live checks in `T/stratum/Es1TestClient.scala` (also runnable from the IntegrationTest dev chain in `IT/stratum/StratumDevChainSpec.scala`)
- [ ] T056 [US1] Run Q2 on dev-node with the scripted ES1 client and an EthProxy miner at once
- [ ] T057 [US1] S5 live window, ≤ 30 min: if the ASIC firmware offers the NiceHash (ES1) protocol, point it at the S5 build in that mode; otherwise run it in EthProxy mode alongside the scripted ES1 client on Mordor. Pass: both dialects accepted in one window, blocks imported with the login coinbase; miner restored. conduit and herald reviews, PR

**Checkpoint**: US1 complete — ASIC and NiceHash-dialect miners mine solo on their own node.

---

## Phase 7: User Story 2 + User Story 3 — S6 Solo for outside miners, abuse, worker stats (Priority: P1/P2)

**Goal**: solo end to end for many outside addresses, abuse limits without root, per-worker statistics, ban admin
RPC. **Independent test**: Q4, Q10. **Reviewers**: prism (security), conduit.

- [x] T058 [P] [US2] Write `T/stratum/AbusePolicySpec.scala`: invalid ratio over `check-after-shares`, malformed limit, busy count, per-IP connections and authorize failures throttle, then disconnect, then ban with expiry; whitelisted CIDRs are exempt from bans but not from verification
- [x] T059 [P] [US2] Write `IT/stratum/SoloTwoMinersSpec.scala` on a dev chain: two sessions with different logins each find a block; each block's coinbase is its finder's login, never the other's or the node's (Q4, FR-019); a third client sending invalid shares is throttled and banned while the first two keep mining
- [x] T060 [P] [US3] Write `T/stratum/WorkerStatsSpec.scala`: counts per (login, worker), hashrate estimate = Σ accepted difficulty over 10 min ÷ window, entries dropped `stats-retention` after the last session closes
- [x] T061 [US2] Implement `M/stratum/AbusePolicy.scala` (R-15) and wire it into `M/stratum/StratumServer.scala` and `M/stratum/Session.scala`; add `stratum_bans`, `stratum_abuse_actions_total`
- [x] T062 [US2] Implement `admin_stratumBan` / `admin_stratumUnban` in the admin service (`M/jsonrpc/`) per `contracts/pool-rpc.md`
- [x] T063 [US3] Implement `M/stratum/WorkerStats.scala` and the opt-in per-login metrics (`metrics.per-login`, `max-logins`, folding into `login="other"`)
- [x] T064 [US2] Enforce solo end to end: a session's jobs come from the (head, login) template; error 27 at the coinbase cap (R-03)
- [ ] T065 [US2] Run Q4 and Q10 on dev-node
- [ ] T066 [US2] S6 live window, ≤ 30 min: the ASIC split across two workers / logins if the firmware allows two pools active (otherwise one ASIC login plus the scripted ES1 client with a second address the user controls). Pass: each found block pays its own login; worker counts in the node match the miner's within one interval; miner restored. prism and conduit reviews, PR

**Checkpoint**: US2 and US3 complete — a public solo endpoint with no custody, and per-worker statistics.

---

## Phase 8: User Story 4 — S7 Event outbox and the `pool` namespace (Priority: P2)

**Goal**: the durable, versioned event stream, block status tracking, and the `pool` RPC namespace with WS
subscription. **Independent test**: Q9. **Reviewers**: vault (write order, kill safety, iterator lifecycle;
`.claude/agent-protocols/storage-rocksdb.md`), conduit.

- [x] T067 [P] [US4] Write the contract fixture `T/stratum/events/PoolEventV1FixtureSpec.scala` pinning the JSON of every envelope and body in `contracts/events-v1.md` (decimal-string seq, chainId and amounts; lowercase 0x hex; `remoteAddr` only when opted in)
- [x] T068 [P] [US4] Write `T/stratum/events/EventOutboxSpec.scala`: seq strictly increasing across a close and reopen of the store; group commit ≤ 50 ms or 1,000 events with the seq counter in the same batch; `block.found` / `block.status` committed before publish; retention by count and age; a read below the oldest seq gets `-32050 gap` with `oldestSeq`
- [x] T069 [P] [US4] Write `T/stratum/FoundBlockTrackerSpec.scala`: checkpoints {1, 7, 32, 64, 128}; canonical, uncle (hash in `uncleNodesList` of a canonical block at n+1…n+7) and orphaned; a status change emits `block.status`; tracking ends at `status-final-depth` (R-13)
- [x] T070 [P] [US4] Write `T/jsonrpc/PoolServiceSpec.scala`: each method of `contracts/pool-rpc.md`; `-32052` while stratum is off except `pool_status`; `pool_subscribe` with `fromSeq` replays then goes live with no gap and no duplicate at the switch; a slow consumer gets `-32051 lagging` (done: the WebSocket half is `T/jsonrpc/server/http/JsonRpcWsPoolSubscribeSpec.scala`)
- [x] T071 [US4] Implement `M/stratum/events/PoolEvent.scala` (ADT + v1 codec) and `M/stratum/events/EventOutbox.scala`: a second `RocksDbDataSource` at `<datadir>/pool-events` with namespaces `e` and `m` (R-11), group commit, replay iterator, retention pruning; add the outbox metrics (done: a third column family `f` holds the found blocks followed, written in the batch of their `block.*` event so a restart resumes them; `m` and `e` are the outbox's own namespace ids, not `Namespaces.scala`'s)
- [x] T072 [US4] Implement `M/stratum/FoundBlockTracker.scala` and `M/stratum/events/PoolEventsPublisher.scala` (`Topic[PoolEvent]`) (done: the publisher is a synchronous listener set, not a `Topic`: `Topic.Subscribe` is asynchronous, so the replay-to-live switch could miss an event published between the subscribe and the head read)
- [x] T073 [US4] Implement `M/jsonrpc/PoolService.scala` and `M/jsonrpc/PoolJsonMethodsImplicits.scala` (the `TxPoolService` pattern); route in `M/jsonrpc/JsonRpcController.scala`; intercept `pool_subscribe` / `pool_unsubscribe` in `M/jsonrpc/server/http/JsonRpcWsServer.scala`; add `pool` to `Apis.available` (not the defaults), `RpcExposureCheck.SensitiveNamespaces` and `TlsStartupCheck`'s `KnownApis` (R-12)
- [x] T074 [US4] Write a kill-and-restart consumer test `IT/stratum/EventConsumerRestartSpec.scala` (Q9, SC-006): node and consumer killed at random; consumer totals equal `pool_workers` totals; no seq reused (done: a child JVM stands in for the node's stratum side, its outbox on RocksDB; five `kill -9` rounds and a clean last run)
- [ ] T075 [US4] S7 live window, ≤ 30 min: ASIC direct to the S7 build on Mordor with a consumer reading `pool_subscribe`; restart the node once mid-window. Pass: every found block has `block.found` then `block.status canonical`; consumer totals equal the node's after the restart; miner restored. vault and conduit reviews, PR

**Checkpoint**: US4 complete — R2 can be built against a stable, fixture-pinned contract (R2 may start now, in
parallel with S8).

---

## Phase 9: User Story 6 — S8 Operations: TUI, alerts, actions, Grafana (Priority: P2) — R1 release gate

**Goal**: FR-060..065 for the node. **Independent test**: Q13–Q15. **Reviewers**: prism (owns `console/`), conduit
(actions → admin RPC), crier (release note). **Exit**: golden frames S/M/L in both glyph sets;
`GrafanaDashboardMetricNamesSpec` green; **R1 release gate**: Q1–Q15 including Q11 (an Etchash ASIC and a NiceHash
rental on Mordor, no proxy).

- [x] T076 [P] [US6] Write golden-frame tests for the Mining view at S, M and L in both glyph sets (`T/console/` next to the existing view goldens), including the worker-detail overlay; assert key `0` is unbound and the view absent on an ETH-family chain
- [x] T077 [P] [US6] Write alert tests (`T/console/AlertsSpec.scala` or its current home): each stratum alert of `contracts/observability.md` § Alerts fires at its threshold; the new `fukuii.tui.alerts` keys are validated at start like the existing ones
- [x] T078 [US6] Add `TuiView.Mining` (key `0`, ETC only) in `M/console/TuiView.scala` and the panels in `M/console/panels/StratumPanels.scala` (listeners, job, shares, verification, workers with detail, found blocks, abuse, event outbox) at the tiers in the contract (as built: the found blocks' `Enter` to the explorer is not wired, since the view has no panel focus and `Enter` opens the selected worker; see `contracts/observability.md` § Ops actions, "As built")
- [x] T079 [US6] Add the one-row stratum summary to `M/console/panels/MiningPanel.scala` (FR-061)
- [x] T080 [US6] Add the stratum alerts and health-bar checks to `M/console/Alerts.scala` and `M/console/AlertThresholds.scala`; thresholds in `R/base/tui.conf`
- [x] T081 [US6] Add `M/console/ops/StratumActions.scala` (ban, unban, kick, drain, resume) through `M/console/ops/ActionRunner.scala`, each calling the same path as its admin RPC; add `admin_stratumKick`, `admin_stratumDrain`, `admin_stratumResume` to `contracts/pool-rpc.md` and the admin service if the existing two do not cover them
- [x] T081a [US6] Implement miner management (FR-068, `contracts/observability.md` § Miner management): a bounded cgminer-API client in `M/stratum/miners/CgminerClient.scala` (JSON over TCP, NUL-terminated replies, per-call timeout, no retry on writes), the `managed-miners` config with `write = false` by default in `R/base/mining.conf`, the Miners panel and miner detail in `M/console/panels/StratumPanels.scala`, and the Disrupt-class actions (addpool, switchpool, enable/disable/removepool, restart, point-here, restore) in `M/console/ops/StratumActions.scala`; tests against a fake cgminer server in `T/stratum/miners/CgminerClientSpec.scala` (replies recorded from the lab ASIC's read-only commands). Live check in T085: `point-here` and `restore` from the TUI drive the S8 window instead of the shell script
- [x] T082 [P] [US6] Write `ops/grafana/ETC Mining/fukuii-stratum.json` per the contract's row table and mirror it to `ops/barad-dur/grafana/dashboards/ETC Mining/fukuii-stratum.json`; extend `T/metrics/ExposedMetricNames.scala` so `GrafanaDashboardMetricNamesSpec` covers it
- [x] T083 [P] [US6] Write `docs/runbooks/stratum.md` (enable, TLS vs plaintext-public, ASIC and NiceHash sizing, farm failover with drain, abuse settings, live-window procedure without the lab's addresses) and the Mining-view row in `docs/architecture/console-ui.md`
- [ ] T083a [P] [US6] MCP stratum tools, prompts and skill (B-896, `contracts/observability.md` § MCP tools): read tools over `M/jsonrpc/PoolService.scala` and `ManagedMiners` (status, workers, found blocks, bans, miners, one miner), answering "not enabled" where stratum, the chain, the role or `managed-miners` rule it out; miner write tools (point-here, restore, restart, enable/disable pool) through the `ManagedMiners` functions the TUI uses, off unless `fukuii.network.rpc.mcp.miner-writes = true` and annotated `destructiveHint`; prompts `mcp_stratum_health_check`, `mcp_stratum_miner_window`; `.claude/skills/fukuii-stratum-operations`; tests against a fake pool and `FakeCgminer` in `T/jsonrpc/mcp/McpStratumToolsSpec.scala`. Checked when merged
- [x] T084 [US6] Run Q13–Q15 on dev-node (2026-12-11, `gate-r1.md`)
- [x] T085 [US6] **R1 release gate**: run Q1–Q12 on dev-node and Mordor, including Q11: the ASIC (≤ 1 h window, rules above) and a short NiceHash rental pointed at the node with no proxy (the rental needs the user's approval and budget); `./scripts/fukuii-test essential` once with stratum off for Q12 / SC-007. Record the results in the PR and on B-607. **Run 2026-12-11** (`gate-r1.md`): all pass but Q11, which passes for shares and payment and found B-818 (the ASIC idles after a found block; blocks R1); repeat Q11 with the ASIC after B-818. The NiceHash half is deferred to B-810 (user). **Q11 rerun 2026-12-12: PASS** (9.5 h, no stall ≥ 2 min) after B-818, B-855 and B-856 were fixed (#2285, #2299, #2300)
- [x] T086 [US6] Prism and conduit reviews; crier drafts the release note; PR. Add the ADR "stratum in the node, rewards out of the node" under `docs/adr/` (plan § Constitution Check VII) **Done 2026-12-13**: prism and conduit found no blocker; their fixes, with forge's second review, merged as #2326 (B-897). The release note is `docs/releases/0.15.0.md`; the ADR is OPS-006 (#2276)

**Checkpoint**: R1 shippable.

---

## Phase 10: User Story 5 — S9 `fukuii rewards` skeleton and ingest (Priority: P3, R2)

**Goal**: the separate rewards process, its config, the event consumer with per-node cursors, the ledger store.
**Independent test**: Q24. **Reviewers**: vault, conduit.

- [ ] T087 [P] [US5] Write `T/rewards/EventConsumerSpec.scala`: idempotent application by (nodeId, seq); cursor written in the same batch as the effects; two nodes feeding one service with independent cursors; a `gap` error stops ingest loudly for that node
- [ ] T088 [US5] Add `R/rewards.conf` per `contracts/config.md` and implement `M/rewards/Rewards.scala`, `M/rewards/RewardsConfig.scala`, launched as `fukuii rewards` from `M/App.scala` like `faucet` (R-17)
- [ ] T089 [US5] Implement `M/rewards/store/LedgerStore.scala` (RocksDB in the rewards datadir, R-18) and `M/rewards/ingest/EventConsumer.scala` (`pool_events` catch-up, then `pool_subscribe`)
- [ ] T090 [US5] Run Q24 on dev-node (two stratum nodes, one rewards service, restart either); vault and conduit reviews, PR

## Phase 11: User Story 5 — S10 Block lifecycle (Priority: P3, R2)

**Reviewers**: forge (reward amounts, fees; mandatory).

- [ ] T091 [P] [US5] Write `T/rewards/lifecycle/BlockLifecycleSpec.scala`: found → immature → mature at `maturity-depth` (Mordor 32, ETC 120) or reversed on orphan; uncles credited at the uncle reward; amounts equal `BlockRewardCalculator` plus receipt fees the miner actually receives
- [ ] T092 [US5] Ask forge for the S10 impact analysis, then implement `M/rewards/lifecycle/BlockLifecycle.scala`, reading reward amounts through the node's own rules (`BlockRewardCalculator` amounts + receipts over RPC), never a copy
- [ ] T093 [US5] Run Q21; forge review, PR

## Phase 12: User Story 5 — S11 Payout schemes (Priority: P3, R2)

**Reviewers**: forge (FPPS fee basis), prism.

- [ ] T094 [P] [US5] Write property tests `T/rewards/scheme/SchemeConservationSpec.scala`: for PROP, PPLNS, PPS and FPPS, Σ credits + fee = reward exactly in wei, remainders to the fee address; a reference calculator fixture for Q20
- [ ] T095 [US5] Implement `M/rewards/scheme/PayoutScheme.scala`, `Pplns.scala`, `Pps.scala`, `Fpps.scala`, `Prop.scala` per data-model.md § Schemes, with the reserve floor (FR-036) and per-miner solo
- [ ] T096 [US5] Run Q20 and Q22; forge and prism reviews, PR

## Phase 13: User Story 5 + User Story 6 — S12 Payouts, signer, rewards metrics (Priority: P3, R2) — R2 release gate

**Reviewers**: prism (security), vault, conduit (listener/TLS).

- [ ] T097 [P] [US5] Write `T/rewards/payout/PayerReconcileSpec.scala`: kill after signing and before the receipt; on restart the cycle reconciles by nonce/receipt with no double payment (Q23)
- [ ] T098 [US5] Implement `M/rewards/payout/Payer.scala`, `Signer.scala`, `LocalKeystoreSigner.scala`, `RemoteSigner.scala` (R-20); no payout key in the node (FR-038)
- [ ] T099 [US6] Add the rewards `/metrics` listener with `ListenerId.RewardsMetrics` (spec 030 TLS), the metrics of `contracts/observability.md` § Rewards, `ops/grafana/ETC Mining/fukuii-pool-rewards.json` + barad-dur mirror, and the rewards registry in `T/metrics/ExposedMetricNames.scala`
- [ ] T100 [P] [US5] Write `docs/runbooks/rewards.md` (schemes, maturity as a risk setting, reserve floor, signer backends, reconciliation)
- [ ] T101 [US5] **R2 release gate**: Q20–Q25 on Mordor with a rewards service attached to the S7+ node; a payout cycle on Mordor paying the user's address; reviews, PR

## Phase 14 (optional): S13 multisend settlement, S14 Kafka bridge

- [ ] T102 [P] [US5] S13: multisend contract settlement behind the `Signer` / `Payer` interfaces; needs a contract audit before any mainnet use (plan § Delivery slices)
- [ ] T103 [P] [US5] S14: Kafka bridge in `fukuii rewards` (FR-039); marshal reviews the `kafka-clients` dependency; a broker outage delays accounting only

---

## Phase 15: Polish and cross-cutting

- [ ] T104 Update `docs/runbooks/` index, `CHANGELOG` via `changelog.d`, and the skills that list mining (`fukuii-mining-operations`) with stratum
- [ ] T105 Set spec 031's lifecycle header to Done after the R1 and R2 gates (or Partly done with R2 carried), and regenerate `specs/README.md`
- [ ] T106 [P] Open a follow-up for EthereumStratum/2.0 and the Merkle settlement (FR-040) if users ask; both are out of scope here (spec § Assumptions)

---

## Dependencies and execution order

```
Setup (T001–T003)
  → S1 (Phase 2) → S2 (Phase 3) → S3 (Phase 4, US1) → S4 (Phase 5, US1) → S5 (Phase 6, US1)
  → S6 (Phase 7, US2+US3) → S7 (Phase 8, US4) ─┬→ S8 (Phase 9, US6) = R1 release
                                                └→ S9 → S10 → S11 → S12 (US5) = R2 release → S13/S14 optional
```

- R1 is a strict chain: each slice reuses the previous one's types and wiring.
- S6 landed before S5 by user decision (2026-12-10): stratum enabled from staging is hardened against abuse by default.
- R2 (S9–S12) can start once S7's contract fixture (T067) is merged, in parallel with S8.
- Within a slice, test tasks marked [P] go first and in parallel; implementation follows; the live window and reviews
  close the slice.

## Parallel examples

- S1: T004, T005 and T006 in parallel (three spec files), then T008 → T009 and T010 in parallel.
- S2: T014–T017 in parallel; T019 → T020 → T021.
- S4: T041–T044 in parallel; T046 alongside T045's forge analysis.
- S7: T067–T070 in parallel; T071 and T073 in parallel once the codec exists.
- S8: T076, T077, T082 and T083 in parallel.

## Implementation strategy

- **MVP = S1 → S3**: an unmodified ASIC mines solo against fukuii's own stratum port (the EthProxy half of SC-002).
  It is useful on its own and is where the riskiest consensus-adjacent work (providers, templates) is proven.
- Then S4 (verification and vardiff) makes it safe to expose; S5 adds NiceHash; S6 makes it a public solo endpoint;
  S7 makes R2 possible; S8 makes it operable and is the R1 release.
- R2 follows as its own release and never blocks R1.

## Backlog rows

Added by T001 on 2026-12-10.

| Slice | Backlog | Status |
|---|---|---|
| S1 | B-770 | open |
| S2 | B-771 | open |
| S3 | B-772 | open |
| S4 | B-773 | open |
| S5 | B-774 | open |
| S6 | B-775 | open |
| S7 | B-776 | open |
| S8 | B-777 | open |
| S9 | B-778 | open |
| S10 | B-779 | open |
| S11 | B-780 | open |
| S12 | B-781 | open |
| S13 (opt.) | B-782 | open |
| S14 (opt.) | B-783 | open |
