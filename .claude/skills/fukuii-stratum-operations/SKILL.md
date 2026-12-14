---
name: fukuii-stratum-operations
description: >-
  Enable and check a Fukuii node's stratum service (ETC/Mordor solo mining for
  ASICs and NiceHash) and manage the operator's cgminer miners through it —
  read status, workers, found blocks and bans with the MCP stratum tools and the
  pool_* RPC, point a managed miner at the node for a window and restore it, and
  triage a quiet or idle miner. Use when asked to turn stratum on, check that
  miners are connected and sharing, point a rig at the node, restore it, restart
  it, or find out why a miner went quiet. ETC-only; reads are free, every miner
  write is confirmed first, bounded and restored afterwards.
---

# Fukuii stratum operations

Read `../CONVENTIONS.md` first. Stratum runs on **ETC and Mordor (PoW) only**,
on the `ingest` role, and is **off by default**. For the node's own miner,
`eth_getWork` and the coinbase, use `fukuii-mining-operations`; this skill is
the service miners connect to, and the miners the operator registered with it.

Two interfaces read the same state:

- **MCP tools** (`mcp` namespace, opt-in per transport): `stratum_status`,
  `stratum_workers`, `stratum_found_blocks`, `stratum_bans`, `stratum_miners`,
  `stratum_miner`; prompts `mcp_stratum_health_check` and
  `mcp_stratum_miner_window`. Where stratum is off, the chain or role does not
  run it, or no miner is registered, each read answers that in text and does
  not fail.
- **`pool` RPC** (opt-in per transport): `pool_status`, `pool_workers`,
  `pool_foundBlocks`, `pool_bans`, `pool_events`. Operator writes on the service
  (`admin_stratumBan`, `_Unban`, `_Kick`, `_Drain`, `_Resume`) are in `admin`.

Both carry miner addresses: serve `mcp`, `pool` and `admin` on loopback or IPC
only, or with client certificates (`fukuii-tls-operations`). A non-loopback
HTTP/WS endpoint serving any of them logs a warning at startup.

## When to use
- Turn stratum on, or confirm it is up after a restart.
- Check miners are connected, sharing and finding blocks.
- Point a managed (cgminer) miner at this node for a test window, then put it back.
- A miner went quiet, idle, or stopped sharing.

## Inputs to gather first
- Network (must be `etc` or `mordor`), RPC port and transport (CONVENTIONS §1).
- `rpc_modules` on that transport: is `mcp` (or `pool`) served? If not, say
  which key to set (e.g. `network.rpc.ipc.apis`) and that it needs a restart.
- For miner work: the miner's name in `fukuii.mining.stratum.managed-miners`.

## Procedure

### 1. Enable stratum (🔴 config edit + restart)
Follow `docs/runbooks/stratum.md` § Enable it: set
`fukuii.mining.stratum.enabled = true` and a listener (default
`127.0.0.1:8008`, `ethproxy` and `es1`). A plaintext non-loopback listener
needs TLS or `allow-plaintext-public = true`. Back up the config, show the diff,
get a go-ahead, restart. The start refuses with the key named if a bound is
wrong or the chain is not ETC/Mordor.

### 2. Check it (🟢)
1. `stratum_status` (or `pool_status`): `enabled: true`, `Serving: true`, the
   listeners, sessions, workers, `sharesPerMin`, `draining: false`, the current
   job's height near `mcp_blockchain_info`'s best block, the outbox `state`.
2. `stratum_workers`: each rig as `(login, worker)`; stale and invalid counts,
   `lastShareAt`, `hashrateEstimate`.
3. `stratum_found_blocks`: status of each found block (pending, canonical,
   uncle, orphaned). "Not available: stratum events disabled" means
   `events.enabled = false`, not a fault.
4. `stratum_bans`: active bans. Lifting one is `admin_stratumUnban` (🟡).
5. `/metrics` `app_stratum_*` and the `fukuii-stratum` Grafana dashboard for
   rates over time (runbook § Monitoring).

### 3. Managed miners (FR-068)
Registered in `fukuii.mining.stratum.managed-miners` (`[{ name, address, port =
4028, write = false }]`), polled every 10 s over the cgminer API. A miner is
read-only unless its entry has `write = true`.

Reads (🟢): `stratum_miners` (all, with active pool and whether it is this
node), `stratum_miner name=<n>` (pools by number, URL, user, status, devices,
temperatures, fans, the point-here record).

Writes (🟡, each one a change to someone's hardware):
`stratum_miner_point_here`, `stratum_miner_restore`, `stratum_miner_restart`,
`stratum_miner_enable_pool`, `stratum_miner_disable_pool`. They are refused,
with nothing sent, unless **both** `fukuii.network.rpc.mcp.miner-writes = true`
(default false; a restart to change) **and** the miner's `write = true`, and
only while its last poll answered. The TUI's Ops view (`miner <name> ...`) does
the same through the same code, and also has `addpool`, `switchpool`,
`removepool` and `restore forget`, which MCP does not.

**Guarded-write rules:**
1. **Ask before every miner write.** Show the tool, its arguments and its
   effect; proceed only on a clear yes. One confirmation covers one call.
2. **Pin what you saw.** Read `stratum_miner` immediately before; pass the
   pool's URL and user exactly as shown as `expect_url` / `expect_user`. Where
   the miner's pools changed since, nothing is sent: read again, ask again.
3. **Bounded window.** On shared hardware a point-here window is **≤ 1 h**,
   agreed up front with an end time.
4. **Always restore.** End every window with `stratum_miner_restore`, then
   confirm with `stratum_miner` that it works for its old pool and has no
   record. The record is in memory only: a node restart forgets it, and then
   the miner must be switched back by hand (cgminer API or its web UI).
5. **Never retry blind.** A write is sent once, within a 15 s deadline. If it
   answers `outcome unknown`, read `stratum_miner` first. A second write to a
   miner while one runs is refused ("in flight"). `restart` is not idempotent.

Point-here window (prompt `mcp_stratum_miner_window`):
1. 🟢 `stratum_status` serving, node synced; `stratum_miner name=<n>`: up,
   writes allowed, no record; note its active pool URL and user.
2. 🟡 confirm, then `stratum_miner_point_here name=<n> expect_url=<url>
   expect_user=<user>`. It always adds the node's plaintext `ethproxy`
   listener as `<coinbase>.<name>`; it takes no URL or user. Where the
   coinbase is not chosen it refuses: set it (`miner_setEtherbase`) first.
3. 🟢 `stratum_miner`: active pool is this node; within minutes
   `stratum_workers` shows its shares.
4. 🟡 at the end, confirm, then `stratum_miner_restore name=<n>`; 🟢 check.

## Decision guide — a quiet or idle miner

Follow `docs/runbooks/stratum.md` (§ Connections: `quiet-resend`; §
Troubleshooting; § Things miners and operators trip over).

| Symptom | Check | Action |
| :-- | :-- | :-- |
| `stratum_miner` says down / not polled | its address and API port; cgminer `api-listen`/`api-allow` | fix the miner's API access; no write is possible meanwhile |
| Up, but its active pool is not this node | `stratum_miner` pools | point-here window (above), or leave it if intended |
| Working for this node, no session in `stratum_workers` | listener address and port from `stratum_status`; `stratum_bans`; `app_stratum_connections_total{outcome}` | a ban (🟡 `admin_stratumUnban`), a refusal cap (runbook § Abuse settings), or a wrong URL |
| Session open, no shares | its minimum difficulty above the session's | a listener with a higher `min-share-difficulty` |
| Shared, then idle on the same job | `Quiet re-sends` / `Quiet fresh jobs` in `stratum_status`; log `quiet for 15s; its job was sent again`, `still quiet after the re-send` | expected recovery (B-818, B-855); if it stays idle past a fresh job, restart the miner (🟡 `stratum_miner_restart`) |
| Many stale shares after each block | head lag; miner latency | runbook § Troubleshooting |

## Deep reference
- `docs/runbooks/stratum.md` (enable, sizing, abuse settings, live window, MCP section)
- `docs/MCP.md` (the MCP tools, prompts and `mcp.miner-writes`)
- `specs/031-mining-pool-service/contracts/observability.md` § Miner management, `contracts/pool-rpc.md`
- `src/main/resources/conf/base/mining.conf` (`fukuii.mining.stratum`)

## Output
CONVENTIONS §4 block. Evidence: `stratum_status` figures, the workers and
miners read, before and after each write. List every 🟡/🔴 call made, its
confirmation, and that each point-here was restored.
