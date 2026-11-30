# Research: an in-node mining pool service for fukuii (ETC)

Status: research only (2026-11-30). No backlog item, no spec yet. Context: Chippr.

## 1. Baseline: open-etc-pool (etclabscore)

Go, GPL-3.0, Redis-backed, last commit 2026-07-10. Four modules in one binary: proxy, api, unlocker, payouts.

| Area | What it does | Gap |
|---|---|---|
| Stratum | EthProxy only (`eth_submitLogin` → `eth_getWork`/`eth_submitWork` over TCP) and HTTP getwork | No EthereumStratum/1.0.0 (NiceHash), no ES/2.0. The `stratum_nice_hash` config block only logs a warning |
| Difficulty | One fixed share difficulty (`proxy.difficulty`) | No vardiff |
| Share check | Etchash verify via go-etchash; dedup in a Redis `pow` zset over 8 blocks | Miner-supplied mixDigest only |
| Payout | PROP only. Fee %, optional `keepTxFees`. ECIP-1017 era math is hard-coded in `unlocker.go` | No PPLNS/PPS/FPPS/SOLO. Reward math is duplicated outside the node |
| Maturity | `immatureDepth` (min 16), `depth` (min 32, example 120); matches blocks and uncles in a ±16 window | Era and Olympia changes have to be re-coded in the pool |
| Payments | One tx per miner, sequential, polls the receipt every 5 s; node-unlocked account (`Sign`) | No batching, hot key held in the node keystore |
| Abuse | Per-IP invalid ratio → `sudo ipset` ban | Off by default |

**Licence:** fukuii is Apache-2.0 and open-etc-pool is GPL-3.0, so no code can be ported. Use it as a behavioural reference only and write a clean-room implementation from the stratum specs.

## 2. What fukuii already has

| Seam | Where | Use for a pool |
|---|---|---|
| Block template with a chosen coinbase | `PoWBlockGenerator.generateBlock(parent, txs, coinbase, ommers, …)` | Per-job coinbase. Pool address for shared schemes, **miner's own address for SOLO** (non-custodial) |
| Prepared-block cache keyed by sealhash | `blockGenerator.getPrepared(powHeaderHash)`, `mining.block-cache-size = 30` | Job → template lookup on submit. 30 is too small for a pool that keeps several jobs per head |
| Settled-head build and stale check | `EthMiningService.workFor` / `workSubmitted`, `stale-threshold = 7`, spec 018 B-293 | Job freshness rules |
| Push of new work | `WorkNotifier` (core-geth `notifyWork` format) | The event to fan out as `mining.notify` |
| Light Etchash verify with ECIP-1099 | `EthashUtils.seed/epoch/hashimotoLight`, `EthashBlockHeaderValidator.powCaches` (2 epochs) | Share verification; ECIP-1099 is already correct |
| Full DAG | `EthashDAGManager` / `EthashDagFile` | Needed for NiceHash-rate share verification (§4) |
| ETC reward math | `BlockRewardCalculator` (ECIP-1017 eras, ommer rewards), `BlockPreparator` (Olympia ECIP-1111 treasury credit) | Pool reward accounting from the node's own consensus code, with no second copy |
| Keystore | `keystore/` | Payout signer, to be replaced (§6) |
| Mined-block path | `SyncProtocol.MinedBlock` | Block submit |

**Gap in the current path:** `eth_getWork` builds a **new block on every call**. That is fine for one rig and wrong for a pool, which needs one template per head (plus recommits) broadcast to every connection.

## 3. Proposed shape

A new optional subsystem `pool/` (ETC only, PoW), off by default, never on the ETH code path:

```
             ┌───────────── fukuii process ──────────────┐
 rigs ──TCP──► StratumServer (Pekko Streams Tcp, NDJSON)   │
 NiceHash    │   ├ ES/1.0.0 (NiceHash)  ├ EthProxy         │
             │   └ session: extranonce, vardiff, worker    │
             │ JobManager ◄── new head / txpool recommit   │
             │   └ templates via generateBlock(coinbase)   │
             │ ShareValidator (light cache | full DAG)     │
             │   ├ share ≤ shareTarget → ShareLedger       │
             │   └ ≤ blockTarget → MinedBlock              │
             │ RoundTracker: candidate → immature → mature │
             │   (reorg/uncle aware, reads BlockRewardCalc)│
             │ ShareLedger (separate RocksDB, not chain DB)│
             └──────────────┬──────────────────────────────┘
                            │ (process boundary)
              PayoutEngine (separate role/process): scheme → credits → batched txs
              Pool API (read-only JSON-RPC namespace `pool_*` + metrics)
```

Payouts run in a **separate process or fleet role** (spec 023 role matrix), because they hold value-moving keys and must be single-writer. Stratum, the share ledger and round tracking live in the node, where the latency gain is: a new head goes straight to `mining.notify` with no RPC poll. open-etc-pool polls every 120 ms.

## 4. NiceHash (EthereumStratum/1.0.0): what is actually required

- `mining.subscribe` returns a session id and an **extranonce** (pool-assigned nonce prefix, usually 2–3 bytes) so rented rigs partition the nonce space. `mining.extranonce.subscribe` and `mining.set_extranonce` must be supported.
- `mining.authorize` takes `wallet.worker` (or an account name).
- `mining.set_difficulty` uses NiceHash units: difficulty 1 = 2^32 hashes, not a raw target.
- `mining.notify [jobId, seedHash, headerHash, cleanJobs]`. `cleanJobs = true` on a new head.
- `mining.submit [worker, jobId, nonceSuffix]`. **No mixDigest is sent**, so the pool must run hashimoto itself for every share. The light path costs CPU per share; at rental hashrate that needs either vardiff tuned to a share-rate budget (e.g. ~10–20 shares/min per connection) or the full DAG in memory (~3+ GB at the current ETC epoch, which `EthashDAGManager` already builds). EthProxy shares can be checked on the light path because mixDigest is supplied.
- NiceHash expects fast job delivery and rejects pools with high stale rates. That favours the in-process design.
- Vardiff: per-session retarget toward the share-rate goal, clamped to [min, max], applied on the next job. Never retarget a job already issued.

## 5. Payout schemes (the mechanism design)

The scheme decides who bears variance and whether pool-hopping pays. Make it a pluggable `PayoutScheme` over one share ledger. Every scheme reads the same records, `(worker, shareDiff, jobHeight, ts)`, weighted by **difficulty, not count** (open-etc-pool counts shares, which only works because its difficulty is fixed).

| Scheme | Variance borne by | Hop-resistant | Operator capital | Notes |
|---|---|---|---|---|
| SOLO | miner | n/a | none | Per-session coinbase = miner address. **Non-custodial**: the node never holds funds, and the operator takes a fee only by agreement. This is the cheapest win |
| PROP | miners | **no** (early-round hopping pays) | none | open-etc-pool parity only; don't make it the default |
| PPLNS (window N×netDiff) | miners | yes | none | Recommended default. A window in difficulty units, not share count, survives vardiff |
| PPS | operator | yes | reserve required | Pays expected value per share at the current net diff. Risk of ruin without a reserve sized to σ of block luck |
| FPPS | operator | yes | reserve required | PPS plus expected fees. **After Olympia (ECIP-1111) the base fee goes to the treasury**, so only the priority fee counts toward "full", which must be estimated from recent blocks. Since ETC fee income is small, FPPS ≈ PPS in practice |
| PPLNS + SOLO hybrid | per miner choice | yes | none | Per-connection choice at `authorize` (e.g. a password field `scheme=solo`) |

Accounting rules common to every scheme:

- Credits stay **immature** until the block passes the maturity depth. ETC's 51% history argues for a conservative default (≥ 120, configurable).
- A pool-found uncle is credited at the ommer reward from `BlockRewardCalculator`. Inclusion rewards earned by the pool's blocks go into the block reward.
- An orphaned round has its credits reversed and **keeps its shares** for PPLNS. PPS carries no such reversal, which is the operator's risk.
- The ledger is idempotent per (blockHash, round). Every state transition is one RocksDB WriteBatch (vault review).

## 6. Payouts and key custody

- Batch: one multisend contract call per payout cycle instead of N sequential txs. Gas and the receipt wait are paid once.
- Nonce reconciliation on restart, as in open-etc-pool's `RESOLVE_PAYOUT`, but automatic.
- Key: don't leave an unlocked keystore account on a node that also serves public stratum. Options, ranked: (a) payout role in a separate process with its own key; (b) **Sigil** threshold signing (MPC) with a policy check on the payout batch, which is a natural fit; (c) an external signer.
- Further out: commit each payout window's share ledger Merkle root on chain and let miners verify their inclusion. That gives auditable PPLNS without trusting the operator's database. It overlaps with FairWins tooling and is not needed for v1.

## 7. Non-functional

- Abuse: per-IP and per-login invalid ratio, malformed limit, connection caps, all in-process (no `sudo ipset`). Expose a ban list over `admin_*`.
- TLS stratum (`stratum+ssl`) reuses spec 030 TLS profiles.
- Metrics: shares by validity, stale rate per worker, vardiff distribution, round luck, payout queue.
- API: a `pool_*` JSON-RPC namespace (conduit) plus a read-only stats endpoint. Leave the frontend out of the node.
- TUI (spec 027/029): a pool panel.

## 8. Protocol and process impact for fukuii

- **No consensus change**, but the build sits on the block-production path. `proposer-import-parity.md` applies: templates must come from `generateBlock`, never a pool-side header builder. **forge** review is required for the job/template and reward-reading code; **vault** for the ledger write order; **flow** for the TCP/stream graph; **conduit** for `pool_*`; **herald** is not needed (stratum is not devp2p).
- ETC/Mordor only. A guard like `ifEthash` keeps it off ETH chains.
- Fleet topology (spec 023): add a `pool` capability and a `payout` role rather than overloading the miner profile.

## 9. Slicing (rough)

| # | Slice | Size |
|---|---|---|
| 1 | JobManager: one template per head/recommit, job IDs, larger prepared cache, `WorkNotifier` fed from it | S |
| 2 | Stratum server (Pekko Streams Tcp) + EthProxy dialect (parity with open-etc-pool) | M |
| 3 | ShareValidator: light verify, difficulty-weighted shares, dedup, stale window; full-DAG mode | M |
| 4 | ES/1.0.0 NiceHash dialect: extranonce, set_difficulty units, vardiff | M |
| 5 | SOLO mode (per-session coinbase). Shippable alone, non-custodial | S |
| 6 | Share ledger (separate RocksDB) + RoundTracker (maturity, orphans, uncles) | M |
| 7 | PayoutScheme: PPLNS, PROP, PPS/FPPS with a reserve check | M |
| 8 | Payout role: batching, reconciliation, signer abstraction (Sigil hook) | M–L |
| 9 | `pool_*` API, metrics, TUI panel, runbook | S–M |
| 10 | Mordor soak: NiceHash rental test, then mainnet | — |

Slices 1→2→3→5 give a usable **solo/NiceHash-capable stratum endpoint without custody**. That is the smallest piece that closes both gaps the user named (stratum for NiceHash, payout choice: solo vs pool) before taking on a ledger or keys.

## 10. ASIC miners

Most Etchash ASIC firmware (Antminer E9 Pro, Jasminer, iPollo) speaks stratum and, as far as known, not HTTP `eth_getWork`. Each firmware's dialect list has not been checked. Today an ASIC therefore needs a stratum proxy between it and fukuii. In-node stratum removes that hop. The ASIC gain comes from slices 1–3 plus 5; the pool accounting adds nothing for ASICs.

What ASICs specifically need:

- **Vardiff.** At open-etc-pool's example fixed difficulty (2 GH/share), a 3.6 GH/s E9 Pro submits ~1.8 shares/s, each costing the node a hashimoto. Vardiff should target one share every ~3–6 s per connection.
- **Extranonce.** A multi-chip unit or a farm splits the nonce space without duplicate shares.
- **Both dialects.** Some firmware offers only EthProxy, some only ES/1.0.0.
- **Real hardware in the test loop.** Dialect quirks don't show up in CI.

## 11. Tradeoffs and decision

**For in-node:**

- Latency: head → `mining.notify` with no RPC polling, so lower stale and uncle rates.
- One binary for an ASIC or NiceHash operator: no Redis, no proxy, no second process to keep in sync.
- Reward accounting reads the node's consensus code (ECIP-1017, ommers, Olympia treasury split). Nothing to re-code at a fork.
- Non-custodial SOLO: the miner's address goes straight into the block.
- Decentralisation: easy solo mining lowers the pull toward the few large ETC pools. This is the network-level reason to do it at all.

**Against in-node:**

- **Attack surface on a consensus process.** A public TCP port where every share, valid or not, costs a hashimoto is a CPU-exhaustion vector aimed at the process that imports blocks. Mitigations: per-IP limits, vardiff escalation on abusers, a share-verification pool kept apart from the import dispatcher. The exposure remains.
- **Resource contention.** The full DAG (3+ GB) sits on top of the node, and share CPU competes with import and SNAP. A JVM out-of-memory error in the pool takes down the node.
- **Custody and liability.** Every shared scheme holds other people's balances: a hot key, legal exposure and, for PPS, a reserve. SOLO avoids all of it.
- **Scope.** Payouts, a frontend, miner support and abuse policy are an operations product, not client work. A pool bug forces a node release.
- **Dead weight on ETH.** None of it applies to ETH chains. It must be off by default and guarded off ETH code paths.

**Decision (proposed):**

- **In node:** stratum (EthProxy + ES/1.0.0), JobManager, ShareValidator, vardiff, SOLO, and a share/round *event stream* (found block, share accepted, round closed).
- **Out of node:** share ledger, payout schemes, settlement and keys, as a separate service that consumes the node's event stream and RPC. This moves the ledger out of §3's in-node box. §12 is the second reason for that split.

## 12. Overlap with a future ETH validator pool

The two systems are not the same, but the **rewards service** behind them is largely shared. Fukuii's own share of an ETH validator setup is thin: it is the EL, so it builds payloads to a `suggestedFeeRecipient` that the CL/VC sets, and it never sees validator identity. The overlap is above the node.

| Layer | ETC PoW pool | ETH validator pool | Shared? |
|---|---|---|---|
| Contribution measurement | Shares: self-proving (a hash meets a target), trustless | Duties: attestation/proposal performance from beacon data, which is an oracle problem | **No**: different sources behind one interface |
| Reward source | Matured blocks and uncles (coinbase) | CL rewards → withdrawals to withdrawal credentials; EL priority fees + MEV → fee recipient | Interface yes, implementation no |
| Maturity | Probabilistic: depth N, orphan/uncle reversal | Finality (2 epochs); penalties and slashing instead of orphans | Same state machine: pending → immature → final / reversed |
| Variance sharing | PPLNS / PPS / FPPS | Smoothing pool for lumpy proposer + MEV rewards; pro-rata by stake for CL rewards | **Yes**: the same math (lumpy Poisson rewards, who bears variance) |
| Hopping / free-riding | Pool-hopping under PROP | Opting out of the smoothing pool before a known big proposal (the proposer schedule is known ~1 epoch ahead); fee-recipient theft | Same mechanism-design problem, different attack |
| Settlement | Batched multisend, or Merkle root + claim | Splitter/fee-vault contract + Merkle rewards tree (the Rocket Pool model) | **Yes**: one Merkle-tree generator + claim contract, EVM on both chains |
| Signing | secp256k1 payout txs: rare, value-moving | BLS12-381 duty signing: every epoch, automatic, liveness-critical, slashing protection (EIP-3076). Also secp256k1 for payouts | Remote-signer **interface** yes; policy differs |

**Signer split:** treat these as two signer classes behind one remote-signer interface. Web3Signer already serves both curves.

- **Consent-class** (payouts, withdrawal-credential changes, voluntary exits): low frequency, value-moving. Human or quorum approval fits, so this is the **Sigil** use case. Threshold ECDSA (secp256k1) is the harder protocol (CGGMP-class).
- **Liveness-class** (validator attestations and proposals): must sign automatically within seconds; the policy is slashing protection (never sign conflicting messages), not consent. Threshold BLS is the easy one because BLS aggregates, and it is what DVT (Obol, SSV) does. A floppy-consent gate here would cost missed duties.

**Shape this implies:** a chain-agnostic rewards service with pluggable parts:

- `ContributionSource`: fukuii share stream | beacon API duties
- `RewardSource`: fukuii matured blocks | withdrawals + fee-recipient receipts
- `Scheme`: PPLNS, PPS, FPPS, smoothing, pro-rata
- `Settlement`: multisend | Merkle root + claim
- `Signer`: consent-class | liveness-class

**Caution:** build the ETC consumer first, with the interfaces *shaped by* the ETH case, but don't build the ETH side before there is a validator to run. Two real consumers before abstracting. The one inexpensive thing to do now is keep the ledger, settlement and signer out of fukuii (§11), so the ETH side can reuse them without touching consensus code. That also keeps the CLAUDE.md rule: the ETC stratum path and the ETH fee-recipient path never meet inside the node.

## 13. Release split

Two independent deliverables. The only coupling is the event contract (§14), and it points one way: the sidecar depends on the node, never the reverse.

| Release | Contents | Usable by | Custody | Depends on |
|---|---|---|---|---|
| **R1: node (fukuii)** | JobManager, stratum (EthProxy + ES/1.0.0), ShareValidator (light + full DAG), vardiff, SOLO (per-session coinbase), per-worker in-memory stats over `pool_*` RPC, **event outbox + `pool_events` API (§14)** | ASIC/NiceHash miners on their own node; a **public solo endpoint** serving outside miners | None | nothing |
| **R2: rewards sidecar** | Share ledger, maturity/reversal state machine, PayoutScheme (PPLNS, PPS, FPPS, PROP), settlement (multisend / Merkle claim), signer (consent-class) | Shared-reward pools | Yes (PPS, and any scheme holding balances); a Merkle claim reduces it but does not remove it | R1's event contract + standard RPC |

- **R1 without R2:** fully useful for solo mining, including solo mining served to others. There is no variance sharing, and no operator fee (no non-custodial fee path; open question 5).
- **R2 is blocked on R1's event contract only.** Ship the outbox and `pool_events` in R1 even with no consumer, or R2 waits on a node release.
- **R2 slices** map to §9 slices 6–8. R1 is §9 slices 1–5 plus the outbox and slice 9's API and metrics.

## 14. Event stream contract

**There is no external standard.** Stratum dialects stop at the miner↔pool wire; every pool (open-etc-pool's Redis keys, miningcore's Postgres tables) uses its own internal model. The format is ours to define.

**Node side: transport-neutral, not Kafka.**

- The node writes a **durable outbox**: an append-only, bounded log with a monotonic `seq` per node, in its own RocksDB instance (not the chain DB; vault review).
- Two read paths:
  - `pool_events(fromSeq, limit)`: replay over HTTP/IPC.
  - `pool_subscribe("events")`: live tail on the existing WebSocket subscription stack (`SubscriptionManager`).
- Consumers resume from their last `seq`, which gives at-least-once delivery. A WebSocket subscription alone would lose events across a disconnect, which is fatal for accounting.
- **No Kafka client in the node.** It would be a heavy dependency on a consensus process, and it would add a failure mode: broker down → block share processing (wrong) or drop events (silent corruption). Solo operators would never use it.
- Retention: bounded by count and age; at minimum ≥ 2× the largest PPLNS window plus the maturity depth. A consumer that falls behind retention gets an explicit `gap` error and never a silent skip.

**Sidecar side: Kafka (or anything) is a bridge.** The sidecar reads `pool_events`, writes to Kafka, and commits its `seq` cursor. A Kafka outage then delays accounting and never touches mining. The Avro (or other) schema for the topics is the sidecar's own and is mapped from the node contract below.

**Contract (v1, JSON, versioned):**

- **Envelope:** `{ v, seq, nodeId, chainId, ts, type, body }`.
  - `seq` is strictly increasing per `nodeId`. `(nodeId, seq)` is the idempotency key.
  - A pool with several stratum nodes orders by `(blockNumber, ts)` across nodes, not by `seq`.
- **Body types:**
  - `share.accepted`: `sessionId, login (address), worker, jobId, blockNumber, shareDifficulty, networkDifficulty, isBlockCandidate`.
  - `share.rejected`: `sessionId, login, worker, jobId, reason ∈ {stale, duplicate, low-difficulty, invalid, malformed}`.
  - `block.found`: `blockHash, blockNumber, sealHash, nonce, mixHash, coinbase, sessionId, login, worker`.
  - `block.status`: `blockHash, status ∈ {canonical, uncle, orphaned}, depth`. Emitted when status changes, and at configured depth checkpoints.
  - `session.opened` / `session.closed`: `sessionId, login, worker, dialect, remoteAddr (optional, operator setting)`.
- **Encoding rules:**
  - Difficulties and wei amounts are **decimal strings** (uint256 exceeds a JSON number).
  - Addresses are 0x-prefixed lowercase hex.
  - Difficulty is sent, never a target: schemes weight by difficulty.
- **Deliberately absent:** rounds, credits, balances, payouts. Those are scheme concepts (PPLNS has no rounds) and live in R2. The node emits facts only: shares, blocks, chain status.
- **Volume check:** 10k connections at one share per 5 s ≈ 2k events/s ≈ 1–2 MB/s of JSON. Fine for the outbox and Kafka, and it also bounds outbox write amplification for vault.
- **Change rule:** additive fields within `v`; a removal or rename bumps `v`. The node serves old `v` for one release. It is a public API, so it gets a contract fixture test in R1.

## 15. Open questions

1. In-process vs sidecar: resolved in §11. Stratum and SOLO go in the node; ledger, payouts and keys go out. §13 has the release split.
2. ES/2.0 (binary-ish, rarely used for Etchash): worth supporting? Probably not.
3. Default maturity depth on ETC mainnet vs Mordor.
4. PPS reserve policy: a hard floor in config, or refuse PPS until a reserve is proven on chain.
5. Fee model for SOLO (none, or a flat fee per found block taken via a coinbase split contract?).
6. Where the rewards service lives: in this repo as a separate sbt module/process, or as its own repo (it serves two chain families and possibly third-party CL/VC stacks)?
7. ETH validator contribution oracle: beacon API polling by the operator (trusted), or provable (attestation inclusion proofs)? This decides whether ETH settlement can be as trust-minimised as ETC shares.
8. Signer: adopt the Web3Signer API as the interface for both classes, so Sigil becomes one backend behind it, or a fukuii-native API?
9. Outbox retention defaults, and whether `remoteAddr` belongs in events at all (privacy vs abuse forensics).
10. JSON-only contract, or also publish a JSON Schema for consumers to validate against?
