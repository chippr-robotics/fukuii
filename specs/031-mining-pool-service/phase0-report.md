# Phase 0 report — external miners against an unmodified fukuii (B-606)

**Status**: In progress (2026-12-02). The gate is **not passed**: P0-1 cannot run as written, P0-2 and P0-3 have not run,
and the two blocking getwork defects (D-1, D-4) are fixed on `spec031/phase0-report` but not yet run against miners.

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
| P0-2 | — | — | SRBMiner-Multi 3.9.2 → open-etc-pool (planned) | EthProxy stratum → getwork | — | — | B-624 | Not run yet (the user approved the miner and open-etc-pool on 2026-12-01) |
| P0-3 | — | — | as P0-2 | Mordor, 24 h | — | — | — | Not run |
| P0-4 | 2026-12-01 | d805ed289 | none (curl) | `eth_submitWork`, random nonce + random mix | 0 / 0 | answered `true` | B-621, B-622 | **Fail** (part a); part b (correct nonce, wrong mix) needs a GPU-found nonce: not run |
| P0-5 | 2026-12-01 | d805ed289 | none (load script) | 50 `eth_getWork`/s for 10 min | — | 30,000 / 30,000 answered, 0 errors | — | **Pass** (baseline recorded) |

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

## Gate

Not passed. The blocking defects (D-1, D-4) are fixed on `spec031/phase0-report`. Still to run, on a build with the
fixes: P0-2 (SRBMiner-Multi 3.9.2 through open-etc-pool at `5cdbe2c`, both approved by the user on 2026-12-01), P0-3
(24 h on Mordor through the same path) and P0-4 part b (a GPU-found nonce with a wrong mix digest), then P0-4 part a
again, now expected to answer `false`.

## Appendix: dev chain config

`~/p0/chains/p0dev-chain.conf`, `~/p0/chains/p0dev-genesis.json` and `~/p0/p0dev.conf` on fukuii-fc; the chain file
follows `docs/runbooks/custom-networks.md` with the values in the header above, and ECIP-1017 monetary policy
(5 ETC first era, era 5,000,000, reduction 0.2).
