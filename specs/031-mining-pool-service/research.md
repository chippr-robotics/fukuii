# Research: Mining Pool Service (spec 031)

Planning research, 2026-11-30. Design input: `research/design-input.md`. Each entry has a decision, the rationale and
the alternatives considered. Code references were checked on `staging` at 0.13.25.

## R-01 What a job is built from, and when

**Decision.** A new `JobManager` subscribes to the existing `blockTopic` (`Topic[NewBlockImported]`,
`NodeBuilder.scala:135`) and treats `head = true` as a new head. It also rebuilds on `mining.recommit-interval` when
the txpool has changed. Templates are built through `SettledHeadBuild` and `PoWBlockGenerator.generateBlock(parent,
txs, coinbase, ommers, None)`, the same path as `eth_getWork` (`EthMiningService.workFor`).

**Rationale.** Nothing in mining listens for heads today: `PoWMiningCoordinator` and `eth_getWork` both poll
`getBestBlock` (`PoWMiningCoordinator.scala:248`). The topic is already published by `BlockImporter` and
`ForkChoiceManager` (one event per newly canonical block, including on a reorg), so push needs no new publisher.
Building through the generator keeps proposer–import parity (`.claude/agent-protocols/proposer-import-parity.md`).

**Alternatives.** Polling at a short interval: this is the open-etc-pool approach (120 ms), adds latency and cost,
and is rejected. A pool-side header builder: forbidden by proposer–import parity.

## R-02 The job registry is the pool's own, not the generator cache

**Decision.** `JobManager` keeps its own map `jobId → Job` holding the `PendingBlock`, for jobs on the last
`stale-threshold` heads. It does not use `PoWBlockGenerator.getPrepared`.

**Rationale.** The generator's cache is `eth_getWork`'s: a 30-entry list scanned linearly, sized and evicted for
one miner's work, which a pool's jobs would evict. A pool looks a job up on every share and must keep it until the
head moves past the stale window. (When this was written `getPrepared` was take-once; it has been non-destructive
since B-625/B-637, which does not change the decision.)

**Alternatives.** Enlarge `block-cache-size` and share the generator's cache. Rejected: the pool's jobs would evict
`eth_getWork`'s work, which external users rely on, and the linear scan does not scale to many jobs.

## R-03 Solo mode: one template per distinct coinbase (main design risk)

**Finding.** The coinbase is part of the executed block. Priority fees and the block reward are credited to it, and
a transaction can read `COINBASE` or the coinbase balance, so the state root depends on it. A template built for one
address cannot be re-labelled for another.

**Decision.**

- Templates are built **lazily per (head, coinbase)** on a bounded build pool: the first session with a given
  address after a head change triggers the build, and later sessions with that address share it.
- The number of distinct coinbases served per head is capped (`stratum.solo.max-coinbases`, default 64).
- Beyond the cap, a new address is refused at authorize with a clear error. Existing sessions are not affected.
- Build latency is measured. If the p99 build time exceeds the job-latency target (SC-003), the plan's fallback is to
  serve the pool-coinbase template first and switch the session with `clean = false` when its own is ready. This is
  measured in slice S2, not assumed.
- **forge reviews** this slice. Whether any shortcut (applying only the reward payment to a shared post-transaction
  state) is safe is forge's call; the default assumes it is not.

**Alternatives.**

- Empty (no-transaction) templates per address: cheap, but it produces empty blocks and forfeits fees. Rejected as a
  default; it is not even offered as an option without forge sign-off.
- Shared pool-coinbase templates with off-chain settlement: that is custody, and it is what R2 exists for.

## R-04 Share verification and its CPU budget

**Decision.**

- **Light path:** a new shared `EthashCacheProvider` replaces the private `getPowCacheData` inside
  `EthashBlockHeaderValidator.validateSeal` (`:48`). The validator and the pool both use it.
  - It holds two epochs.
  - It computes `makeCache` outside the atomic update, so concurrent callers no longer compute it twice (today
    `makeCache` runs inside `updateAndGet`).
  - It is a no-behaviour-change refactor of consensus-adjacent code: forge review, existing validator specs must pass
    unchanged.
- **Full-DAG path:** a shared `EthashDatasetProvider` over `EthashDagFile`/`MappedDag` that holds the **current and
  next** epoch around a boundary. Today `EthashDAGManager` is per-miner, single-epoch and deletes the previous file,
  so jobs issued just before a boundary could not be verified just after it.
- **CPU budget:** verification runs on a dedicated bounded `IORuntime`, modelled on `DiscoveryRuntime.apply(computeThreads)`
  (`network/discovery/DiscoveryRuntime.scala:33`), with a bounded queue.
  - On overflow the share is answered "busy", counted, and charged to the session's abuse score; it is never queued
    without bound.
  - Block import and sync never share this pool (FR-017, SC-005).

**Rationale.** NiceHash's EthereumStratum/1.0.0 sends no mix digest, so every share needs a hashimoto. EthProxy
shares carry one, but it must still be checked: a forged mix digest is the cheapest attack.

**Alternatives.** Trust the miner's mix digest (EthProxy) and spot-check. Rejected: it is unsafe on a public port.

## R-05 Verify before submitting a block

**Decision.** A share meeting the network target is fully verified (hashimoto result ≤ network target, mix digest
recomputed) before `SyncProtocol.MinedBlock` is sent.

**Finding for Phase 0.** Today `EthMiningService.workSubmitted` (`:183-213`) forwards `MinedBlock` with no PoW check:
an invalid `eth_submitWork` goes straight into the import pipeline. Import validates the seal, so this is probably
safe, but Phase 0 must confirm how it behaves under invalid submissions: rejected cleanly, no peer broadcast, no crash,
no blame on peers. Any defect goes to the backlog (FR-003).

## R-06 TCP transport

**Decision.**

- Pekko Streams `Tcp().bind` (plaintext) and `Tcp().bindWithTls` with
  `createSSLEngine = () => TlsServerEngine.newEngine(ctx)` (TLS).
- Per-connection flow: `Framing.delimiter("\n", maxLine = 4 KiB)` → JSON decode → session stage → encode.
- A connection is closed on oversize lines, a read idle timeout, and a cap on outstanding responses.
- One port serves both dialects (R-07).

**Rationale.** No Pekko Streams TCP server exists in `src/main`. P2P uses classic Pekko IO (`ServerActor.scala:119`)
and IPC uses a thread per connection (`JsonRpcIpcServer`); neither fits 10k connections. Streams gives backpressure
per connection. **flow reviews** the graph.

**Alternatives.** Classic Pekko IO: workable, but it needs manual backpressure. Netty: a new dependency with no
benefit over Pekko.

## R-07 Dialect detection on one port

**Decision.** The first message decides the dialect:

- `mining.subscribe` whose second parameter starts with `EthereumStratum/` selects **ES/1.0.0** (NiceHash).
- `eth_submitLogin` or `eth_getWork` selects **EthProxy**.
- Anything else closes the connection.

Separate ports per dialect are allowed by config, but not required.

## R-08 Difficulty units

**Decision.**

- Internally a share difficulty is an integer **expected hash count** `d`, so share target = ⌊2²⁵⁶ / d⌋. This is
  the same unit as block difficulty, so the network target and the share target compare directly.
- **EthProxy:** the job's third element is the share target as 32-byte hex.
- **ES/1.0.0:** `mining.set_difficulty` sends `D = diff1Target / shareTarget` as a double, where the spec's
  `diff1Target = 0x00000000ffff0000…0000` (64 hex chars). Since diff1Target = 0xffff·2²⁰⁸ ≈ 2²²⁴, one NiceHash
  difficulty unit ≈ 2³² hashes.
  - Shares are checked against the **integer** target the node derived and remembered for that session's job, never
    against a re-parsed double.
  - Rounding is conservative: the node's target ≤ the miner's. **Amended in S5 (2026-12-10):** the opposite way. The
    node judges shares against the integer target of the job's difficulty, and `D` is rounded **up** to the smallest
    double whose target ⌊diff1Target / D⌋ is not easier than it, so the miner's target ≤ the node's and a miner never
    finds a share the node rejects as low. The two differ by less than one unit in the last place of `D`; the node
    credits the job's difficulty, never more.

**Source.** NiceHash `EthereumStratum_NiceHash_v1.0.0.txt`. It gives diff1 and says "same way as with Bitcoin";
the formula is the Bitcoin convention. Pinned by a property test against worked values.

## R-09 ES/1.0.0 session details

**Decision.**

- **Extranonce:** 2 bytes per session by default (3 configurable), allocated from a per-node counter and unique among
  live sessions. The miner nonce is the low `8 − n` bytes, and the full nonce is `extranonce ‖ minernonce`. A
  submitted miner nonce of the wrong length is rejected as malformed.
- **Messages:**
  - `mining.notify [jobId, seedHash, headerHash, clean]`, in the order the spec's notify example uses.
  - `mining.set_difficulty` is sent before the first job and before any job whose difficulty changed.
- **Not specified by NiceHash, our defaults:**
  - `mining.extranonce.subscribe` is accepted.
  - `mining.set_extranonce` is used only when the allocator must move a session.
  - The subscription id is a random 16-byte hex value with no meaning.
  - Errors are `[code, message, null]` using the codes in `contracts/stratum.md`.
- **Duplicates:** a share is a duplicate when its `(jobId, full nonce)` was already seen. The window is the job's
  lifetime.

## R-10 Vardiff

**Decision.**

- Per session, retarget toward `target-share-interval` (default 5 s).
- Evaluate every `retarget-shares` (default 16) accepted shares or `retarget-time` (default 60 s), whichever comes
  first.
- Change by the measured ratio, clamped to ×0.5–×2 per step and to `[min-difficulty, max-difficulty]`.
- The new difficulty applies to the **next** job only. An unchanged job is re-sent with `clean = false` so the miner
  picks up the new difficulty.
- **Initial difficulty:** a per-dialect default (NiceHash expects a high start), overridable by an authorize password
  field `d=<n>` within bounds.

**Rationale.** It is the common pool algorithm, it is predictable, and it is testable with a simulated clock.

## R-11 Event outbox store

**Decision.**

- A **second RocksDB instance** at `<datadir>/pool-events`, opened through the existing `RocksDbDataSource` with its
  own namespaces:
  - `e`: events, key = 8-byte big-endian seq;
  - `m`: meta (next seq, contract version).
- Events are group-committed: one `WriteBatch` per ≤ 50 ms or 1,000 events, and the seq counter is in the same batch.
- Replay is an iterator from a seq. Retention prunes by deleting a key range (count and age).
- **vault reviews** write order, kill safety and iterator lifecycle (`.claude/agent-protocols/storage-rocksdb.md`).

**Rationale.** It must survive restarts with no seq reuse (FR-022) and must not touch the chain DB. There is no
precedent for a second instance, but `RocksDbDataSource(rocksConfig(dir), namespaces)` is reusable.

**Alternatives.**

- An append-only file: needs custom indexing and crash recovery.
- A column family in the chain DB: rejected, because it couples pool load to chain storage, which FR-022 forbids.

**Loss window.** A crash can lose ≤ 50 ms of un-committed events. Those events were never served, so consumers see no
gap. Shares in that window are lost to accounting. This is documented, and acceptable because a share is a
statistical sample. **Block-found events are committed synchronously**, so none is ever lost.

## R-12 RPC namespace and subscription

**Decision.**

- New namespace `pool`:
  - added to `Apis.available` (`NodeBuilder.scala:1055`);
  - **not** in `DefaultHttpWsApis`;
  - added to `RpcExposureCheck.SensitiveNamespaces`, because it carries miner addresses and optionally IPs;
  - added to `TlsStartupCheck`'s `KnownApis`.
- Service and codec follow the `TxPoolService` + `TxPoolJsonMethodsImplicits` pattern.
- `pool_subscribe` / `pool_unsubscribe` are intercepted in `JsonRpcWsServer` (next to `eth_subscribe`, `:248-275`) and
  gated on the `pool` namespace. They are served by a `PoolEventsPublisher` actor fed by a `Topic[PoolEvent]`, not by
  `SubscriptionManager`, whose types are chain events.
- Ban-list edits go in `admin_*` (`admin_stratumBan`, `admin_stratumUnban`). Reading the list is `pool_bans`.
- **conduit reviews.**

## R-13 Block status tracking (canonical / uncle / orphaned)

**Decision.** A `FoundBlockTracker` keeps the pool's found blocks until they pass `stratum.events.status-final-depth`
(default 128). On each head event it checks, at depth checkpoints {1, 7, 32, 64, 128}:

- canonical: `getCanonicalHashByNumber(n) == hash`;
- uncle: the hash appears in `uncleNodesList` of a canonical block at n+1…n+7;
- otherwise orphaned.

It emits `block.status` when the status changes and at each checkpoint.

**Rationale.** There is no published reorg event (`ChainReorganised` is an import result, not a topic). Re-checking
at checkpoints is enough and cheap. The rewards service decides maturity itself (FR-032/033). The node only reports
facts.

## R-14 TLS and bind policy

**Decision.**

- New `ListenerId.Stratum` (`tls/TlsProfile.scala:21`), a `TlsConfig.stratum` resolver using `tlsBlock`, registration
  with `TlsReloader`, and a row in `BindPolicy`.
- **Plaintext public bind:** most ASIC firmware cannot do TLS, so a non-loopback plaintext stratum bind is a
  legitimate need. `BindPolicy` refuses it unless `stratum.allow-plaintext-public = true`, which is the explicit
  opt-out pattern of spec 030. A startup warning names it.
- **conduit/prism** review the security of the listener.

## R-15 Abuse policy

**Decision.**

- In-process ban table keyed by remote IP and by login. Scores:
  - invalid ratio over a window;
  - malformed count;
  - verification-busy count;
  - connection count per IP;
  - authorize failures.
- Penalties: throttle (difficulty raised and a submit-rate cap), then disconnect, then ban with expiry.
- No `sudo`, no `ipset`: the node is not given root.
- The ban list is readable via `pool_bans` and editable via `admin_*`.
- Whitelist by CIDR for farm LANs.

## R-16 Metrics and TUI

**Decision.**

- A `StratumMetrics` `MetricsContainer`, Micrometer with the `app_` prefix. Metrics:
  - sessions by dialect;
  - shares by outcome;
  - verification latency and queue depth;
  - job-latency histogram (head to notify, SC-003);
  - per-coinbase build time;
  - outbox seq and lag;
  - ban count.
- Per-worker metrics are **not** labelled by worker; label cardinality would explode. Per-worker data is served via
  `pool_workers`.
- The TUI `MiningPanel` (`console/panels/MiningPanel.scala`) gains a stratum summary row via `MiningSample`.
- A dedicated TUI Mining view (key `0`, which is unbound today) carries the detail, and Grafana gets two dashboards.
  The full list of metrics, panels, alerts and actions is `contracts/observability.md`.
- Per-login series are opt-in and capped (default 200, overflow folded into `other`) for farms that want per-rig
  Grafana charts.
- The TUI reads the node in-process like its other readers (`TuiStatusProbe`), not over `pool_*` RPC.
- R2's metrics are served by its own listener and added to `ExposedMetricNames`, so
  `GrafanaDashboardMetricNamesSpec` covers both dashboards.

## R-17 R2 packaging: same jar, separate process

**Decision.**

- R2 is a subcommand of the same distribution, `fukuii rewards`, following the faucet precedent:
  `faucet/Faucet.scala`, own config `conf/faucet.conf`, own `ListenerId`, talks to a node over JSON-RPC with TLS
  (`FaucetRpcClientTls`).
- It runs as its **own OS process** with its own config (`conf/rewards.conf`) and datadir.
- It imports nothing from the node runtime except shared domain, crypto and RLP code. In particular it uses
  `BlockRewardCalculator` for reward amounts (FR-032) without a copy.
- This resolves design-input open question 6. A separate repository was rejected: it would duplicate the reward rules,
  or have to depend on fukuii as a library, which has no published artifact.

## R-18 R2 ledger store

**Decision.** A RocksDB instance in the rewards datadir via the same `RocksDbDataSource`. Namespaces:

- `c` consumer cursors per nodeId;
- `s` shares by (height, seq);
- `b` pool blocks;
- `k` credits;
- `p` payments;
- `n` nonces.

A single-writer actor applies one event batch per `WriteBatch`, together with the cursor advance, so idempotency
holds by construction (FR-031).

**Alternatives.** PostgreSQL (open-etc-pool uses Redis, miningcore uses Postgres): better ad-hoc queries, but an
external service for operators and a new dependency. Rejected for v1; a read-only export can come later.

## R-19 Payout scheme mathematics

Fixed in `data-model.md` § Schemes. Notes:

- **PPLNS window:** in difficulty units, `N × networkDifficulty` at block time, default N = 2.
- **PPS rate:** `shareDiff / networkDiff × expectedBlockReward × (1 − fee)`, where the expected reward is
  `BlockRewardCalculator` for the height.
- **FPPS:** PPS plus the expected priority fees, taken as the mean of miner-received fees over the last 256 blocks.
  After Olympia that excludes the base fee (ECIP-1111).
- **PROP:** for open-etc-pool parity only; not the default.
- **Reserve:** the operator's reserve check reads the payout address balance minus unpaid credits.

## R-20 Payout execution and signer

**Decision.**

- **R2 v1:** individual transactions with pipelined nonces, at most K in flight (default 16), no contract.
- A `Signer` interface with backends:
  - `local-keystore` (`KeyStore.unlockAccount` → `Wallet.signTx(tx, Some(chainId))`) in the rewards process;
  - `remote` (a Web3Signer-compatible HTTP signer);
  - later `threshold` (consent-class, e.g. Sigil).
- Reconciliation on start: for each pending payment, look up the receipt, then the nonce vs. `eth_getTransactionCount`,
  then re-send with the same nonce, or mark paid. Nothing is ever re-sent with a new nonce while the old one could
  still land (FR-037).
- A batched multisend contract is a later R2 slice (S13). It needs a contract audit and is not needed for correctness.

## R-21 Message broker bridge

**Decision.** Out of the R2 core. An optional later slice (S14) adds a Kafka bridge to `fukuii rewards`. It is a new
dependency (`kafka-clients`), justified then, and it is never in the node (FR-025, FR-039).

## R-22 Spec clarifications (planning defaults; the user may override)

| Marker | Default adopted | Why |
|---|---|---|
| FR-027 remote address in events | Opt-in, default off (`stratum.events.include-remote-addr = false`); always in node logs at debug and in the ban table | Privacy by default; forensics remain possible |
| FR-033 maturity depth | ETC mainnet 120, Mordor 32, configurable | 120 is the established pool convention. ETC's 2020 reorgs (thousands of blocks) exceeded any practical depth, so depth is a risk setting, not a guarantee; this is documented in the runbook |
| FR-040 auditable Merkle settlement | Out of R2 scope; a later spec | Keeps R2 bounded; the design input records the idea |

## R-23 Phase 0 test matrix (gate, B-606)

| Case | Chain | Path | Software (any one per row; record the version) | Pass |
|---|---|---|---|---|
| P0-1 | private dev chain, low difficulty | HTTP getwork | an Etchash GPU miner (lolMiner, TeamRedMiner, T-Rex, BzMiner, SRBMiner, Rigel) | ≥ 10 blocks imported, expected coinbase and reward |
| P0-2 | same | EthProxy stratum proxy → fukuii getwork | the same miner via a stratum proxy (running open-etc-pool's proxy as a tool is fine; nothing is ported) | ≥ 10 blocks imported, no proxy errors |
| P0-3 | Mordor | P0-1 path | the same | 24 h, crosses an epoch, head followed throughout, stale rate recorded |
| P0-4 | dev chain | `eth_submitWork` with a bad nonce / mix digest | curl | rejected cleanly, no broadcast, no crash, no peer blame (R-05) |
| P0-5 | dev chain | `eth_getWork` at 50 req/s | a load script | node stays healthy, and the cost of building a block per call is measured: the number R-02 replaces |

The report goes to `specs/031-mining-pool-service/phase0-report.md`.

## R-24 What is deliberately not built

- EthereumStratum/2.0.
- A web frontend.
- An ETH validator component (FR-051 shapes the R2 interfaces only).
- A fleet `pool` role: spec 023 roles are not implemented in code yet, so stratum is a config switch, and a role
  mapping is added when 023 lands.
