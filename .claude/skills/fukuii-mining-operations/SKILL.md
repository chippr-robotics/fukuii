---
name: fukuii-mining-operations
description: >-
  Validate and control Ethereum Classic (ETC) PoW/Ethash mining on a Fukuii node
  — check mining state, start/stop the internal miner, set the coinbase, inspect
  hashrate and work, and wire up external miners. Use when asked to start/stop
  mining, verify a miner is producing blocks, change the reward address, or debug
  why mining isn't working. ETC-only (PoW); status checks are read-only,
  start/stop/set-etherbase are reversible writes under the guarded-write protocol.
---

# Fukuii mining operations

Read `../CONVENTIONS.md` first. ETC is PoW/Ethash — mining is real here (never on
ETH-mainnet PoS networks). Status reads are 🟢; `miner_start`/`miner_stop`/
`miner_setEtherbase` are 🟡 (confirm — they change block production and rewards).
The `miner_*` methods need the `miner` namespace: opt-in over HTTP and WebSocket
(`network.rpc.http.apis = "eth,net,web3,fukuii,miner"`), on by default over IPC —
check `rpc_modules` first. `eth_mining`, `eth_hashrate`, `eth_coinbase` and the
external-miner methods stay in `eth`. `eth_setEtherbase` is a deprecated alias of
`miner_setEtherbase` (served only where `miner` is enabled).

For the **stratum service** (ASICs and NiceHash connecting to the node) and the
operator's cgminer miners (point-here, restore, restart), use
`fukuii-stratum-operations`.

## When to use
- Start or stop block production without restarting the node.
- Confirm the node is actually mining and earning to the right address.
- Connect/validate an external miner (stratum/getWork) against the node.

## Prerequisites
- ETC (or other PoW) network, node **fully synced**, Ethash consensus.
- `mining { mining-enabled, coinbase }` configured (`base/mining.conf`). A miner
  with no/zero coinbase earns nothing — check first.
- Built-in CPU miner only: the full Ethash DAG is a memory-mapped file in
  `pow.ethash-dir` (`full-R23-<seed>`, geth's layout), not on the Java heap. It
  is 1 GiB + 8 MiB per epoch: 3.27 GiB on Mordor at epoch 290, 3.84 GiB on ETC
  mainnet at epoch 364. The page cache needs roughly that much free RAM beside
  the heap for a good hashrate; do not raise `-Xmx` for it. External miners
  (getWork) and header validation use the light cache only, so a node with
  mining off never builds a DAG. Generation is single-threaded (~5 min/GiB).

## Procedure
1. **Status** (🟢) — `eth_mining` (bool), `miner_getStatus`, `eth_hashrate`,
   `eth_coinbase`. MCP `mcp_mining_status` answers all of it at once, with the
   node's share of recent blocks and the DAG of this epoch and the next.
2. **Confirm readiness** (🟢) — node synced (`eth_syncing == false`) and coinbase
   set to the intended address. Mining while unsynced wastes work.
3. **Start** (🟡) — `miner_start` (params `[]`). Then re-check `eth_mining == true`
   and watch `eth_hashrate` climb.
4. **Stop** (🟡) — `miner_stop`.
5. **Change reward address** (🟡) — `miner_setEtherbase("0x…")` (or
   `eth_setEtherbase`). Double-check the address before confirming — misdirected
   rewards are unrecoverable.
6. **External miners** (🟢/config) — expose `eth_getWork` / `eth_submitWork` /
   `eth_submitHashrate`; point the external miner at the RPC endpoint.
7. **Persisting across restarts** (🔴 — config edit + restart) — set
   `mining.mining-enabled = true` and `mining.coinbase` in `fukuii.conf`.

## Troubleshooting
| Symptom | Check |
| :-- | :-- |
| `eth_mining` false after `miner_start` | consensus is Ethash? node synced? errors in log |
| Mining but no rewards | coinbase correct? blocks actually sealed (check tip author) |
| Zero/low hashrate | CPU/external miner; `mine-rounds`; resource starvation; built-in miner: free RAM below the DAG size (page cache) |
| DAG regenerated at every start | file in `pow.ethash-dir` truncated/corrupt or deleted; log `DAG file ... unusable` / `disagrees with the light cache` |

## Deep reference
- `docs/runbooks/mining-operations.md` (config, external-miner integration)
- `../fukuii-stratum-operations/SKILL.md` and `docs/runbooks/stratum.md` (the stratum service, managed miners)
- `src/main/resources/conf/base/mining.conf`, `base/pow.conf`

## Output
CONVENTIONS §4 block. Evidence = before/after `eth_mining`/hashrate/coinbase;
list every 🟡 call and its confirmation.
