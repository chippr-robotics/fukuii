# Phase 0 report — external miners against an unmodified fukuii (B-606)

**Status**: Done (2026-12-10). P0-2's miner half passed on Mordor on dev-node with an Etchash ASIC; the user closed the
gate on 2026-12-10 and waived P0-3 (see "Gate"). The rest of the record below is unchanged from the hand-over.

**Host**: fukuii-fc, not dev-node. The user moved Phase 0 here on 2026-12-01 because dev-node is running spec 021.
fukuii-fc has an AMD Radeon RX 6500 XT (4 GB, Navi 24) under Windows 11, and the node runs in WSL2 (Ubuntu 26.04,
mirrored networking, 12 GB).

**Build**: `staging` at `d805ed289` (0.13.38), `sbt dist`, run from the zip with no change.

**Dev chain** (`p0dev`, config in the appendix): ETC rules with every fork through Spiral at block 0, ECIP-1099 at
block 0, Olympia off, chain ID `0x7937`, network 31031, genesis difficulty `0x4000000`, no peers, discovery off,
`mining-enabled = false`, `protocol = pow`, RPC `eth,net,web3,fukuii,admin` on loopback only.

## Results

| Case | Date | fukuii commit | Miner / proxy + version | Path | Blocks found / imported | Stale / rejected | Defects (B-ids) | Pass |
|---|---|---|---|---|---|---|---|---|
| P0-1 | 2026-12-01 | d805ed289 | none exists (see below) | GPU miner → HTTP getwork | — | — | — | **Not runnable**: no maintained AMD Etchash miner speaks HTTP getwork |
| P0-2 (node half) | 2026-12-02 | 5f96b14b5 | open-etc-pool `5cdbe2c` + Redis 8; blocks from the built-in CPU miner (`p0mine`) | pool → `eth_getBlockByNumber("pending")` + `eth_getWork` | 18 heads followed | 0 rejected, 0 errors, 0 panics | B-624 (fixed) | **Pass**: one job per head (18 for 18), pool height = head + 1 |
| P0-2 (miner half) | 2026-12-10 | v0.14.0 release jar (`d537cf431`) | iPollo Etchash ASIC (cgminer firmware, EthProxy) → open-etc-pool `5cdbe2c` + Redis 8 | Mordor: stratum → `eth_getWork` / `eth_submitWork` | 241 / 241 (blocks 17,560,784–17,561,055; coinbase the user's address) | 297 shares accepted, 1 rejected, 16 hardware errors, 0 stale; 0 pool errors | none | **Pass** (≈ 11 min window: the user capped the Mordor footprint at 1 h and stopped once it passed) |
| P0-3 | — | — | — | Mordor, 24 h, across an epoch boundary | — | — | — | **Waived by the user** (2026-12-10): Mordor footprint; the boundary risk moves to S1's golden vectors and S4's boundary test (`tasks.md` T006, T041) |
| P0-4 | 2026-12-01 | d805ed289 | none (curl) | `eth_submitWork`, random nonce + random mix | 0 / 0 | answered `true` | B-621, B-622 | **Fail** (part a) — fixed |
| P0-4 (rerun) | 2026-12-02 | 5f96b14b5 | built-in CPU miner (`p0mine`) + `submit_checks.py` | `eth_submitWork` on a block the miner sealed | 1 / 1 (block 5) | wrong mix → `false`; random → `false`; real nonce+mix → `true` once (duplicate, head unchanged) | — | **Pass** (parts a and b) |
| P0-5 | 2026-12-01 | d805ed289 | none (load script) | 50 `eth_getWork`/s for 10 min | — | 30,000 / 30,000 answered, 0 errors | — | **Pass** (baseline recorded) |
| P0-5 (rerun) | 2026-12-02 | 5f96b14b5 | none (load script) | 50 `eth_getWork`/s for 10 min, shared template | — | 30,000 / 30,000, 0 errors | — | **Pass**: p99 5.5 ms (was 6.7), 2.9 ms CPU/call (was 3.5) |

### P0-1: no miner to run

The case assumes a GPU miner that mines Etchash over HTTP getwork (`eth_getWork`/`eth_submitWork` against the node's
JSON-RPC URL). There is none for this card, checked against each project's README, usage file and every release note
(2026-12-01):

| Miner | HTTP getwork | Etchash | Note |
|---|---|---|---|
| lolMiner 1.98a | no ("ETHV1 … ETHPROXY" only) | yes | maintained, closed source |
| TeamRedMiner 0.10.21 | no ("stratum+tcp and stratum+ssl URLs are supported") | yes | unmaintained since 2024; Navi 24 not listed |
| SRBMiner-Multi 3.9.2 | no (`--esm 0` "getwork/ETHPROXY" is the EthProxy stratum dialect over TCP) | yes | maintained, closed source |
| ethminer 0.18.0 | yes (`-P http://…`) | **no** (30,000-block epochs only) | archived 2019 |
| etcminer1/etcminer 0.1.0 | yes | unverified | one release (2022), unknown author |

At the user's decision no adapter was written to make the case run: the absence is the result. Every maintained
Etchash GPU miner reaches a node only through a stratum endpoint, so an operator today cannot point outside miners at
fukuii without a third-party proxy. This is the gap R1's stratum server closes (spec Summary; SC-002).

### P0-4: bad submissions (part a)

`eth_getWork`, then `eth_submitWork` with a random nonce and a random mix digest for the returned header hash:

- The call answered **`true`**. A header hash the node never issued answered `false`.
- The node logged `RegularSync$Logic - Block mined [number = 1, hash = …]` at INFO, and nothing else.
- The head stayed at 0, and `eth_getBlockByHash` for the bogus hash returns `null`: nothing was stored, nothing was
  broadcast (no peers; and broadcast happens only on an import to the top), no exception escaped, and no peer can be
  blamed (`informFetcherOnFail = false`). Repeated after a restart with the same result.

What the pass criterion allows ("answered `false` or rejected by import") holds narrowly: import does reject it. The
answer and the silence are defects, D-1 and D-2 below.

### P0-5: getwork load

50 `eth_getWork` calls per second for 600 s (22:30–22:40), each in its own thread, against the idle dev chain at
block 0, on loopback HTTP. Script: `~/p0/scripts/getwork_load.py` on fukuii-fc. Node CPU read from `/proc/<pid>/stat`.

| Calls | Errors | Latency p50 / p95 / p99 / max | Node CPU | CPU per call |
|---|---|---|---|---|
| 30,000 | 0 | 2.8 / 4.8 / 6.7 / 74 ms | 104.3 s in 600.7 s = 0.17 cores (idle: 0.008) | 3.5 ms |

This is the baseline the shared template (R-02) replaces. Each call builds a block on the head, so the cost scales with
the poll rate times the number of pollers; a stratum server that builds once per head and pushes removes it.

## Defects

Analysis by forge (read only, 2026-12-01), compared with core-geth. File:line are at `d805ed289`.

| Id | Defect | core-geth | Effect | Severity | Backlog |
|---|---|---|---|---|---|
| D-1 | `eth_submitWork` answers `true` without checking the seal: `EthMiningService.workSubmitted` (`jsonrpc/EthMiningService.scala:183-209`) checks staleness, copies nonce and mix, sends `MinedBlock` and returns `true`. Import fails it later in `BlockExecution` (Ethash seal), as `BlockImportFailedAt` | `remoteSealer.submitWork` (`consensus/ethash/sealer.go`) calls `verifySeal` first; on failure it logs Warn "Invalid proof-of-work submitted" and returns `false` | A miner or pool records a false "block found". Every bogus submit opens the tx-gossip gate (`onCaughtUp()`) and takes the import lock, during which a real mined block is dropped (`BlockImporter.scala:769`) while RPC still answers `true`; `recordBlockMined` counts it | **Blocking** (fix before S2) | B-621 |
| D-2 | `BlockImporter` logs nothing below ERROR: its logger is named after `classOf[BlockImporterImpl]` (`BlockImporter.scala:629`), which logback files under `…sync.regular` = ERROR (`logback.xml:238`); the INFO entry at `:240` names `…regular.BlockImporter`, and logback separates names only at `.` and `$` | — | Every BlockImporter warning and info line is lost, including "Failed to execute mined block", B-293's "mined block dropped" and the orphan-blacklist warnings | Non-blocking for the gate; fix with D-1 | B-622 |
| D-3 | `eth_getWork`'s target is not 32 bytes: `ByteString((2^256 / difficulty).toByteArray)` (`EthMiningService.scala:162`) is shorter, or 33 bytes with a sign byte at difficulty ≤ 2; `WorkNotifier` sends the same value | `common.BytesToHash(…).Hex()`, always 32 bytes | open-etc-pool ignores `work[2]`; ethminer-style clients and the S3 stratum codec need 32 bytes | Non-blocking for the gate; fix before S3 | B-623 |
| D-4 | `eth_getBlockByNumber("pending")` returns the head, not head + 1: on the unified layout always (`ResolveBlock.scala:190-199`); on the hash layout only when no mining build or `getWork` has filled the pending block | the miner's worker builds a pending block on every head, mining or not | open-etc-pool reads `pending` for the height and difficulty it checks shares against, so its view is one block behind | **Blocking** for R1 with an unmodified open-etc-pool | B-624 |

| D-5 | `eth_submitWork` removed the prepared block on any submit (`PoWBlockGenerator.getPrepared`), so after D-1's fix one bad share would take the work from the miner still solving it | `submitWork` reads `works[sealhash]` without deleting; works are pruned when stale | A valid solution after a bad share answered `false` | Fixed with D-1 | B-625 |
| D-6 | The stale rule took work two blocks older than core-geth (`best - number > threshold`), and was checked before the seal (forge review) | accepted while `number + staleThreshold > currentBlock.number` (head + 1), after `verifySeal` | Stale work announced that core-geth drops | Fixed with D-1 | B-636 |

**Fixes** (branch `spec031/phase0-report`, 2026-12-02): D-1, D-2, D-3, D-4, D-5 and D-6 are fixed. D-4 makes
`pending` one block built on the head and shared with `eth_getWork` (core-geth `newWorkLoop`), on both chain families:
the ETH source follows geth ≥ 1.14 `Miner.getPending`. Reviewed by forge (ETC: safe to merge) and beacon (ETH: safe
to merge). `compile-all`, `formatCheck` and 430 targeted tests pass. Gaps the reviews found against core-geth and
geth are in the backlog: B-626, B-627, B-628 to B-631, B-637 to B-647.

Refuted: after the bogus submit the fetcher's status line read `block=0 top=1 behind=1`. That is the idle fetcher's
probe (`BlockFetcher.scala:157-159` sets `top = best + 1` on every status print with no peers), not an effect of the
submit.

### Reruns on the fixed build (2026-12-02, `5f96b14b5`)

- **P0-4.** On `p0mine` the built-in miner sealed block 5 (the template `eth_getWork` served, one seal hash for that
  height). Its nonce with a wrong mix digest answered `false` and logged "Invalid proof-of-work submitted"; a random nonce
  answered `false`; its real nonce and mix answered `true` once — a duplicate of the imported block (core-geth answers
  duplicates `true`), with the head unchanged. A miner's later valid solution is still found after a bad share (B-625).
- **P0-2, node half.** open-etc-pool followed 18 heads the built-in miner made: 18 "New block to mine" lines, each at
  head + 1 with the header `eth_getWork` served (before #2207 the height was one behind, D-4, and a fresh header on every
  120 ms poll would have rebuilt the job each time). No RPC errors, no "sick" upstream, no panic. Without a stratum
  miner the share and submit side of the pool was not exercised.
- **P0-5.** The shared template removed the build per call; the per-call cost left is HTTP and JSON: p50/p95/p99/max
  2.5 / 4.1 / 5.5 / 33 ms, 86.8 s CPU in 600.5 s (0.145 cores), 2.9 ms per call.
- **Built-in miner, live** (not a Phase 0 case, run for #2209): 10 blocks mined to the chosen coinbase, timestamps
  strictly increasing, 50 ETC paid, `pending` and `eth_getWork` at head + 1. The run found B-677 (a genesis with no
  alloc was never mined), fixed in #2209.

## Gate

**Closed by the user (2026-12-10).** All blocking defects found (D-1, D-4) are fixed. P0-2's miner half ran on Mordor on
dev-node with the lab's Etchash ASIC through open-etc-pool to the unmodified v0.14.0 release and passed (row above). The
user waived P0-3 to keep the Mordor footprint small: an ASIC at about 12× Mordor's difficulty wins most blocks while it
runs. The epoch-boundary coverage P0-3 would have given is carried by golden vectors in S1 and a boundary test in S4.

Notes from the run, for R1:

- The ASIC speaks the EthProxy dialect through open-etc-pool with no setting changed, so S3's EthProxy codec is the
  first dialect it can test directly.
- open-etc-pool `5cdbe2c` crashes (nil pointer in `fetchPendingBlock`) while fukuii is still syncing and returns no
  pending block; it ran under a restart loop until the node served work. Not a fukuii defect: fukuii correctly serves
  no work while syncing (B-655/B-656).
- At this hashrate Mordor blocks arrive every 2–3 s for the window; job push latency (SC-003) matters on Mordor more
  than on mainnet.

## Hand-over

For whoever runs the remaining cases (dev-node, or fukuii-fc after the Defender exclusion). The kit is in `phase0/`.

1. **Build** the head of the branch that carries #2207 and #2209 (or `staging` once merged): `sbt dist`.
2. **P0-2, miner half** (dev chain): start a node with `phase0/p0dev.conf`, Redis, and open-etc-pool with
   `phase0/open-etc-pool-config.json`. Point SRBMiner-Multi 3.9.2 (sha256 `47ae0f8a…f86ba`, approved 2026-12-01) at it:
   `SRBMiner-MULTI.exe --algorithm etchash --pool 127.0.0.1:8008 --wallet <addr> --worker rig1 --esm 0 --disable-cpu`.
   On fukuii-fc Windows Defender quarantined the binary (2026-12-01 22:30); restoring it needs an exclusion only the
   user can add. Pass: ≥ 10 blocks found by the miner imported with coinbase `0x0310…0310`, no proxy protocol errors,
   the pool's `SubmitRejected` count 0 for valid blocks. Then run `phase0/submit_checks.py` against the same node.
3. **P0-3** (Mordor): a synced Mordor node (the DAG is ~3.5 GB at epoch 291: tight on a 4 GB card), the same pool with
   upstream Mordor, 24 h, timed to cross an epoch boundary (every 60,000 blocks, ~9 days apart on Mordor — schedule from
   `eth_blockNumber`). Pass: head followed throughout (lag ≤ 3 blocks), found blocks imported, stale rate recorded.
4. **Record** each run as a row above and set this file's status and the spec's status line.

Things the next runner should know:

- An etherbase must be set (`mining.coinbase` or `miner_setEtherbase`): with the shipped default, `eth_getWork` and the
  built-in miner give no work (B-648).
- `eth_getWork` gives no work while the node reports syncing; a peerless private node is not syncing (B-655/B-656).
- `mining.recommit-interval` defaults to 2 s: work is rebuilt only while it is served and new transactions arrived.
- Mining logs are at ERROR by default except `EthMiningService`/`PoWPendingSource` (WARN). For the coordinator's reasons
  ("Mining waits: …") run with a logback copy that sets the `consensus` loggers to DEBUG.
- One heavy JVM at a time on the host (a node, or sbt), and on WSL unset `SBT_OPTS` before sbt (it overrides `.jvmopts`).

## Appendix: dev chain config

The configs, pool config and scripts used are in `phase0/` (see its README); the chain file follows
`docs/runbooks/custom-networks.md` with the values in the header above, and ECIP-1017 monetary policy (5 ETC first era,
era 5,000,000, reduction 0.2).
