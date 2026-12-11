---
date: 2026-12-11
authors:
  - chippr
categories:
  - Specs
slug: in-node-stratum-mining
description: fukuii can now serve stratum to miners directly from the node on ETC and Mordor, so a miner's work comes from the chain's own head and a found block goes straight to import, with no pool software in between. It is merged and off by default; its live release gate is still open.
---

# Point your miners at the node: in-node stratum in fukuii

Mining ETC with outside hardware has meant running a stack beside the node: a pool or proxy, a database such as Redis,
and a `getWork` poller that asks the node for work on a timer. Each part adds a hop, a failure mode and a place where
funds can sit.

<!-- more -->

!!! note "Status"
    This is merged code, not a release. Stratum is off by default and limited to ETC and Mordor. Its live release gate
    (R1) has not closed, and we do not call it production-ready yet. The post says what the code does today.

## Why stratum belongs in the node

With `fukuii.mining.stratum` enabled, miners connect to the node itself. There is nothing to run between the miner and
the chain.

- **Work comes from the head.** The job manager subscribes to the node's head topic and builds templates with the same
  generator `eth_getWork` uses, so a job is built by the code import will check it with. A new head becomes a clean job
  on every authorized session; there is no polling interval in the path. The target is under one second at the 99th
  percentile, and `app_stratum_job_latency_seconds` measures it.
- **Found blocks go straight to import.** Every share is verified by recomputing the hashimoto before it is credited.
  A block that meets the network target is handed to import in the same process, one block per parent.
- **Vardiff and abuse protection are built in.** Each session retargets toward one share per `target-share-interval`.
  The abuse policy scores each IP address: a first strike throttles it, a second closes the connection, a third bans it.
- **Operators have controls.** `admin_stratumBan`, `admin_stratumUnban`, `admin_stratumKick`, `admin_stratumDrain` and
  `admin_stratumResume`, and the same actions in the terminal dashboard (`--tui`), where the Mining view is key `0`.
  Drain refuses new connections and leaves open sessions alone, which is what you want before restarting one node of a
  failover pair.
- **Managed miners.** Register ASICs in `managed-miners` and the node reads their cgminer API: hashrate, temperatures,
  the active pool, and whether that pool is this node. Writes (point a miner here, switch back) are opt-in per miner
  with `write = true`.
- **Found blocks are tracked.** `pool_foundBlocks` and the `app_stratum_found_block_status` metric follow each block
  from pending to canonical, uncle or orphaned.
- **Metrics and a dashboard.** `/metrics` carries the `app_stratum_*` series, and the repository ships a
  `fukuii-stratum` Grafana dashboard in the "ETC Mining" folder.

## Non-custodial by construction

Every session is solo. A miner logs in with its own address, and that address is the coinbase of the blocks that
session finds. The protocol pays the block reward straight to the miner's address. No pool wallet or operator holds the
funds, and there is no payout step to trust. The node holds no payout key, and plaintext stratum carries a login
address, not a key.

A node serves a bounded number of distinct coinbases per block (`solo.max-coinbases`, 64 by default), and one IP address
may log in with at most 8 addresses unless you raise `abuse.max-coinbases-per-ip`. See the runbook before sizing a farm.

## Extending it: for pools and developers

The node records facts and pays nobody. [OPS-006](https://github.com/chippr-robotics/fukuii/blob/main/docs/adr/operations/OPS-006-stratum-in-node-rewards-out.md)
records that decision: stratum in the node, rewards out of it.

- **`pool_*` JSON-RPC.** `pool_status`, `pool_workers`, `pool_foundBlocks`, `pool_bans`, `pool_events` and
  `pool_subscribe` (WebSocket). The namespace is opt-in on every transport. Add it to `apis` only for hosts you trust.
- **A durable event outbox.** Sessions, shares, found blocks and block status changes are written to an ordered log in
  `<datadir>/pool-events`, apart from the chain database. Each event has a `seq`, and `(nodeId, seq)` is the
  idempotency key. Sequence numbers are contiguous within one node's store. Read with `pool_events(fromSeq)`, or replay
  and then follow live with `pool_subscribe`. If retention has pruned what you asked for, you get error `-32050` with
  the `oldestSeq`, never a silent hole. A live consumer that falls behind is disconnected with `-32051` and resumes
  from its last seq. The contract is versioned (`events-v1`) and needs no broker.
- **Accounting and payouts live outside the node.** Build them on the event stream. The planned rewards service (R2,
  `fukuii rewards`) is a separate process with its own ledger and signer, and is not built yet. If you write your own,
  read reward amounts from the node's rules and do not copy them.
- **Dialects.** One port serves `ethproxy` (`eth_submitLogin`, `eth_getWork`, `eth_submitWork`), which most ASIC
  firmware speaks, and `es1` (EthereumStratum/1.0.0). The first message of a connection picks the dialect. The `es1`
  dialect is implemented, but we have not tested a live NiceHash order, so treat NiceHash as deferred.
- **Config.** The keys are in the commented `fukuii.mining.stratum` block of `mining.conf`. The default listener is
  `127.0.0.1:8008`. A plaintext listener on a non-loopback address refuses to start unless you enable TLS or set
  `allow-plaintext-public`.

```hocon
fukuii.mining.stratum {
  enabled = true
  listeners = [
    { interface = "127.0.0.1", port = 8008, dialects = ["ethproxy", "es1"] }
  ]
}
```

Point a miner at `192.0.2.10:8008` with a login such as `0x...c0ffe` for the reward address.

## What is next

The live release gate for R1 on Mordor with real hardware is still to be run, and the rewards service (R2) comes after
it. No release version carries this yet. The full setup is in the
[stratum runbook](../../runbooks/stratum.md).

Spec: [031 mining-pool-service](https://github.com/chippr-robotics/fukuii/blob/main/specs/031-mining-pool-service/spec.md)
