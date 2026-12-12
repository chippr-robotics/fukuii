# Fleet fencing

**Audience**: operators of an ingest node, and the control plane (Orbita) that replaces one.

A fence stops an `ingest` node from writing the chain, durably, so that another node can take over as the single
writer (spec 023 DC-3) without the two writing at once. Unlike a stop, a fenced process stays up: its admin surface and
its JSON-RPC reads keep answering, so it can be observed, copied from and unfenced without a restart. The fence
survives a restart: a fenced node comes back fenced.

The paths are on the admin listener (default `localhost:8560`); their shapes, codes and bodies are in the
[admin API reference](../api/admin-api.md).

## When to fence

Fence an ingest node before anything else is allowed to write its chain:

- before the consensus client is repointed to a standby ingest node;
- before the datadir is copied to seed a standby (or stop it: a stop also leaves the datadir consistent, but the copy
  then has no running source to compare with);
- before a standby is promoted after a failover drill.

The fence is the control plane's tool. fukuii does not know about the fleet (spec 023 DC-4); see
[Two ingest nodes](#two-ingest-nodes-fukuii-cannot-tell).

## Fencing

```
curl -s -X POST localhost:8560/lifecycle/fence -d '{"timeoutSeconds": 30}'
```

`fence` is synchronous: the answer comes when every step below is done, or when one fails. Every step is bounded by
what is left of `fukuii.admin.drain-timeout` (30 s by default), or the body's `timeoutSeconds`. It is served on
`ingest` only (`400 not_supported_by_role` elsewhere), from `running` or `draining`. Each step logs a `[FENCE]` line.

| Step | What happens | Where it applies |
|------|--------------|------------------|
| 1 | The lifecycle state becomes `fenced` and the gates go up at once: transactions answer `-32021 ingest is fenced` (`eth_sendRawTransaction`, `eth_sendTransaction`, `personal_sendTransaction`); chain-writing RPC answers `-32021` (`admin_importChain`, the chain-writing `testing_*` / `test_*` methods, the mining methods); `engine_*` methods that read or move the chain answer `-32021`, never `INVALID` or `SYNCING`; the miner and the stratum JobManager stop. | every ingest; the miner and stratum only where they are enabled |
| 2 | The Engine API listener closes gracefully: requests in flight are answered, keep-alive connections close, the port stops listening. | where the Engine API is enabled (`network.engine-api.enabled`), whatever the chain |
| 3 | The state recovery refuses new requests. | where a state recovery exists |
| 4 | `SyncProtocol.Pause` to the sync controller, `Paused` awaited: the block under way is finished, no new import starts, background workers stop, a SNAP or heal child stops as a crash would. | every ingest that runs a sync controller |
| 4b | The state recovery's queue drains and a running recovery is awaited. | where step 3 applied |
| 5 | The chain-insert lock is taken and released, so no writer is inside it; with `pruning.mode = inmemory` the state cache is persisted under it. | every ingest |
| 6 | Each registered fenceable hook runs, in registration order (the record exporter of spec 025 persists its position). | where a hook is registered |
| 7 | `fleet.fenced = <epoch ms>` is written in one synced write. | every ingest |

The answer is `200` with the health body: `"fenced": true`, `"lifecycle": "fenced"`, `"ready": false`. A second
`fence` answers `200` again and re-runs every step (each is idempotent).

### When a step fails: fail closed

A step that fails answers `500 hook_failed` (the message names the step), and one that does not finish within the bound
answers `504 timeout`. In both cases the node **stays fenced in memory**, the gates stay up, and `fleet.fenced` is
**not** written. Nothing is rolled back: a node that reported `running` with its sync paused or its Engine API closed
would be worse than one that reports `fenced`.

Then either retry `fence` (it re-runs every step, and writes the marker once they all pass) or `unfence`. Until the
marker is written, a crash or a restart comes back **unfenced**: fence it again before repointing anything. Read the
marker's state from the log (`[FENCE] Fenced in <n> ms: ... fleet.fenced written`) or from `fenced` in `/health` after a restart.

Step 5 is not cut by the bound: the write of the in-memory state cache (`pruning.mode = inmemory`) runs to its end
once it has begun, so a `504` at step 5 can come later than the bound by the length of that write.

A `fence` while an operation that cannot be paused is running (a checkpoint import, the combined recovery scan, the
Path-scheme publish) is meant to answer `409 busy` naming it. That detection is a follow-up: today such a fence waits
at step 4 and answers `504 timeout` at its bound, fenced in memory as above. Retry once the operation has ended.

## What a fenced process does and does not do

| Does | Does not |
|------|----------|
| Serves `/health`, `/ready` and the lifecycle paths on the admin listener | Import a block, from peers, the Engine API, `admin_importChain` or a mined block |
| Answers JSON-RPC reads (`eth_getBlockByNumber`, `eth_call`, ...) | Admit a transaction submitted over RPC (`-32021`) |
| Keeps its peers (it still answers their requests) | Bind the Engine API port, or answer an `engine_*` method that moves the chain |
| Answers `engine_exchangeCapabilities` and `engine_getClientVersionV1` while the listener is up (step 1 to 2) | Mine, serve stratum jobs or `eth_getWork` templates |
| Exports its figures on the metrics port (`app_fleet_fenced` = 1) | Run a state recovery or export records |

`ready` is false while fenced, and `/health` says `"fenced": true`, so a load balancer that follows `/ready` takes the
node out of rotation. `eth_syncing` answers in the paused sync's shape (B-435): `highestBlock` 0 and `currentBlock` the
head, which a client may read as synced; read `/health`, not `eth_syncing`, to tell a fenced node. Transactions
gossiped by peers are not refused by the fence: the gate is on RPC submissions only, and a fenced node does not mine
them.

What the fence does not stop, and why it is acceptable:

- a payload build that `engine_getPayload` left running when the Engine API closed may still write state nodes, which
  are content-addressed: it writes no block and moves no head;
- a `test_importRawBlock` or `test_mineBlocks` that began before step 1 (test namespaces only, never on a production
  node) runs its block to the end; one that begins after step 1 is refused with `-32021`. `testing_commitBlockV1` and
  `test_rewindToBlock` look at the fence again under the chain-insert lock, so none of them writes after step 5;
- with `pruning.mode = inmemory`, step 5 persists the state cache, the nodes the pruning would still have dropped within
  `pruning.history` included. Once on disk they are not pruned again: a small cost on disk at each fence.

## Restart while fenced

A node whose datadir carries `fleet.fenced` starts fenced (`ingest` only), and logs at WARN:

```
starting FENCED: no import, no export, Engine API not bound; POST /lifecycle/unfence to resume
```

On such a start:

- the lifecycle state is `fenced` before anything else starts, and the gates are up;
- the chain-file import of `fukuii.import-chain-file` does not run;
- the sync controller is not started, and the Engine API is initialised but not bound;
- the state recovery refuses requests;
- the miner and the stratum JobManager are not started; they start at the first unfence (a start that fails there is
  tried again by the next unfence, from the part that failed: the JobManager is spawned once);
- the crash repairs still run before anything else (the start-up repairs of the state, the best block and the stored
  bodies, the genesis and the datadir records): they finish what a killed process left half done, work on the datadir
  only and fetch nothing from the network (a body refetch the stored-body repair arms is made by the sync, after the
  unfence), and skipping them would leave a fenced datadir inconsistent. An exporter's
  hook (spec 025) must check its export position against the chain at its `onUnfence`, as a repair may have moved the
  head below it;
- the Engine API port (8551) is not bound, so a port already taken or a bad TLS certificate on it is not found at the
  start: it is found at the first unfence, which answers `500 hook_failed` with the marker written back. A TCP liveness
  probe on 8551 sees the port closed and restart-loops a node that started fenced: probe the admin listener's
  `/health` instead.

A fence asked while the node starts (the admin listener is up before the miner and stratum start) leaves the miner and
stratum to the first unfence, as a fenced start does.

## Unfencing

```
curl -s -X POST localhost:8560/lifecycle/unfence
```

`unfence` is synchronous and bounded like `fence`, served on `ingest` only, from `fenced` only (`409
invalid_transition` otherwise). In order:

1. the state recovery's drain, where it still refuses requests (a retried fence that failed between steps 3 and 4b);
2. `fleet.fenced` removed, in one synced write;
3. where the Engine API is enabled, a new listener is bound around the same controller. If the bind fails (the port is
   taken), `fleet.fenced` is written back, the node stays fenced and the answer is `500 hook_failed`;
4. the payload builds the Engine API held are cleared and the gates come down;
5. the state recovery reopens;
6. `SyncProtocol.Resume`, `Resumed` awaited (on a node that started fenced, the sync's first start);
7. the miner and the stratum JobManager start again where they were running (on a node that started fenced, for the
   first time);
8. each fenceable hook's unfence (the exporter resumes from its position);
9. the state becomes `running`, last.

A step that fails answers `500 hook_failed`, and an unfence that does not finish within its bound `504 timeout`. The
node stays fenced, and is fenced in fact: an unfence that got past step 1 is rolled back, in the fence's order, each
part only where the unfence reached the step that opened it: the gates up again and the miner and stratum stopped, the
Engine API listener closed, the state recovery refusing requests, the sync paused and the state recovery drained, the
hooks that unfenced fenced again, and `fleet.fenced` written back last, with the time of the original fence. The
roll-back has its own bound of 10 s past the unfence's, so a `504` can come that much later. A part of it that fails is
logged at ERROR, naming what it left open, and the marker is written back whatever failed before it; if the marker
cannot be written either, the log says that a restart now comes up unfenced: fence again. Then retry `unfence`: it
starts over from step 1.

## Drain, stop and SIGTERM of a fenced node

- `POST /lifecycle/drain` of a fenced node answers `202` and the state stays `fenced`; from then on JSON-RPC answers
  `503 node is draining` and the drain waits only for the reads already in flight. A drained node is not unfenced:
  `unfence` answers `409 invalid_transition`, and only `stop` follows.
- `POST /lifecycle/stop` and SIGTERM drain first, then stop. The fence marker stays, so the next start is fenced.
- SIGTERM's drain is bounded by `fukuii.admin.drain-timeout` but at most half of `fukuii.shutdown-timeout` (15 s by
  default, so 7.5 s), because each step of the stop that follows is bounded by `shutdown-timeout`. Keep the
  orchestrator's grace period (`docker stop -t`, `TimeoutStopSec`) above the drain bound plus the stop. To drain for
  longer, `drain` (or `stop` with `timeoutSeconds`) before the signal.
- `fence` itself is not bounded by `shutdown-timeout`: it is bounded by `drain-timeout` or `timeoutSeconds` (up to
  3600 s). The admin listener keeps a connection open for up to 3720 s while it waits for the answer.
- That idle timeout is the listener's, for every connection: Pekko has none per request. Up to 64 clients that open a
  connection and send nothing hold it for an hour, and `/health` and `/ready` are refused while they do. A trade-off
  taken on a listener that binds loopback by default; keep the port off any network you do not control.

## Two ingest nodes: fukuii cannot tell

Two processes started with the same chain and `--role ingest` on the **same** datadir cannot both run: the second
fails on the datadir lock. On **different** datadirs both run and both write their own copy of the chain, and fukuii
cannot detect it: a node does not know about the fleet (spec 023 DC-4). If both follow the same consensus client, or
both mine, the chain sees two writers.

Preventing that is the control plane's job: fence the old writer and see `200` (or `fenced: true` in `/health`) before
the new one is pointed at the consensus client or allowed to mine. A fence that answered `500` or `504` did not write
the marker; a restart of that node would make it a writer again.
