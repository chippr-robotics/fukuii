---
name: fukuii-node-configuration
description: >-
  Safely edit a Fukuii node's HOCON configuration and choose an operating mode —
  network selection, datadir, RPC apis/ports, sync mode (SNAP vs fast), mining,
  and resource settings — with a back-up-then-restart discipline. Use when asked
  to change config, enable an RPC namespace, switch sync strategy, set the
  datadir, or pick an operating profile. Editing config and restarting is an
  irreversible/disruptive action under the guarded-write protocol.
---

# Fukuii node configuration

Read `../CONVENTIONS.md` first. Almost every config change needs a restart → 🔴
(back up config first; the node is unavailable during restart).

## When to use
- Enable/disable an RPC namespace (e.g. add `mcp` or `admin`).
- Switch sync mode, set the datadir, change ports, tune resources.
- Pick an operating profile for a role (RPC provider, miner, bootnode, …).

## Config model
- HOCON, layered: base fragments in `src/main/resources/conf/base/*.conf`
  (`network.conf`, `sync.conf`, `mining.conf`, `db.conf`, …) composed per network
  (`etc.conf`, `mordor.conf`, `sepolia.conf`, `hoodi.conf`, …). Operators override via their own
  `conf/fukuii.conf` and `-Dconfig.file=`.
- Templates worth reading: `conf/enterprise-template.conf`,
  `src/universal/custom-config-example.conf`.

## High-value keys (verified)
| Concern | Key(s) |
| :-- | :-- |
| RPC namespaces | `network.rpc.http.apis`, `network.rpc.ws.apis`, `network.rpc.ipc.apis`; each falls back to `network.rpc.apis`. Defaults: HTTP and WebSocket `eth,net,web3,fukuii`; IPC `eth,net,web3,fukuii,personal,debug,admin,miner,txpool,trace`. `personal`, `debug`, `admin`, `miner`, `qa`, `txpool`, `trace` and `mcp` are opt-in over HTTP (🟡 config change; a warning is logged at startup when a sensitive one is enabled on a non-loopback HTTP/WS endpoint) |
| RPC bind/port | `network.rpc.http.{interface,port,mode}` (default `localhost:8546`, `http`) |
| Sync strategy | `sync.do-snap-sync`: SNAP when true, regular sync from genesis when false (ETC/Mordor — EL manages sync directly). Fast sync was removed; `do-fast-sync` is ignored with a warning |
| Rapid sync | `sync.checkpoint-sync-file` / `-url` (→ `fukuii-checkpoint-service`; ETC/Mordor only) |
| Chain family selector | `network-type` (in `base/chains/<chain>.conf`): `"etc"` for ETC/Mordor, `"eth"` for ETH/Sepolia (verified in `eth-chain.conf` / `sepolia-chain.conf`). This selects the consensus/fork-dispatch path; ETH/Sepolia additionally requires the `engine-api` section with a `jwt-secret-path`. |
| Fork dispatch | ETC uses `forBlock()` and `EtcForkSchedule` (block-number forks; Bastion / Olympia Zero / Frames may activate by block number or timestamp); ETH/Sepolia uses `OsakaOpCodes` / `forTimestamp()` (timestamp forks). These code paths MUST NOT be mixed. |
| Engine API | `network.engine-api.{enabled,interface,port,jwt-secret-path}` — ETH/Sepolia only; the CL connects here; default port 8551, disabled by default. Enable and set `jwt-secret-path` to connect a CL client. |
| Mining | `mining.mining-enabled`, `mining.coinbase` (ETC/Mordor only → `fukuii-mining-operations`) |
| TLS | a profile under `tls.profiles` and `tls { enabled, profile, client-auth }` on `network.rpc.http`, `network.rpc.ws`, `network.engine-api` or `metrics`; a non-loopback `interface` needs TLS or `allow-insecure-bind = true` (→ `fukuii-tls-operations`). `mode = "https"` + `certificate` is deprecated, mapped to a profile until 0.13.0 |
| P2P | `network.server-address.port`, `network.discovery.port` (default `30303`) |

## Procedure
1. **Back up current config** (🟢) — copy `fukuii.conf` aside (`fukuii-backup-restore`).
2. **Make the smallest change** (🔴) — edit one concern at a time; keep overrides
   in the operator config, don't hand-edit shipped `base/*.conf`.
3. **Validate before restart** — sanity-check HOCON syntax; cross-check key paths
   against the `base/*.conf` source (typos silently fall back to defaults).
4. **Restart & verify** (🔴) — restart, then confirm the change took effect
   (e.g. `rpc_modules` for enabled apis, `eth_syncing` for sync mode) and run
   `fukuii-node-health-check`.
5. **Roll back** — if the node misbehaves, restore the backed-up config and restart.

## Deep reference
- `docs/runbooks/node-configuration.md`, `docs/runbooks/operating-modes.md`
- `src/main/resources/conf/base/` (authoritative key names/defaults)

## Output
CONVENTIONS §4 block. Evidence = the key(s) changed, old→new values, and the
post-restart verification result.
