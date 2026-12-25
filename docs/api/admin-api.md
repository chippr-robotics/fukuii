# Admin API

Every Fukuii process serves a small HTTP surface for the system that runs it: an orchestrator, a load balancer's
health probe, a monitoring agent. It answers one question the same way on every role, **is this node healthy, and is it
ready to be used?**

This is the operator's copy of the admin contract of spec 023 (`specs/023-fleet-topology/contracts/admin-api.md`).
It serves the two read-only paths below and four lifecycle signals: `drain`, `fence`, `unfence` and `stop`. The
[fleet fencing runbook](../runbooks/fleet-fencing.md) explains when and how to fence an ingest node.

The admin API is separate from the [JSON-RPC API](./JSON_RPC_API_REFERENCE.md). It never serves chain JSON-RPC: a
`POST /` with a JSON-RPC body answers `404`. It does not serve `/metrics` (that stays on the metrics port) or GraphQL.

## Listener

| Key | Default | Meaning |
|-----|---------|---------|
| `fukuii.admin.enabled` | `true` | `false` turns the listener off. |
| `fukuii.admin.interface` | `"localhost"` | The address it binds. |
| `fukuii.admin.port` | `8560` | Its port; it must differ from the P2P, JSON-RPC, Engine API, metrics and stratum ports. |
| `fukuii.admin.allow-insecure-bind` | `false` | Accept plaintext, unauthenticated requests on a non-loopback interface. |
| `fukuii.admin.ready-lag-blocks` | `64` | The most a node may be behind its source and still be ready. |
| `fukuii.admin.drain-timeout` | `30.seconds` | How long a drain waits for JSON-RPC requests in flight (see [Drain and stop](#drain-and-stop)). Must be longer than zero. |

Plain HTTP, one listener per process, started before the P2P and JSON-RPC listeners and closed last when the process
stops, so a node that is starting or stopping can still be observed.

If the port cannot be bound, the node refuses to start with `Refusing to start: the admin server cannot bind ...`.

A connection is closed after 3720 s with no traffic, past the longest synchronous signal (`fence`, `unfence`), whose
connection moves nothing while it waits for its answer. Pekko has no idle timeout per request, so this one applies to
every connection, and the listener takes at most 64: up to 64 clients that open a connection and send nothing hold it
for an hour, and `/health` and `/ready` are refused while they do. A trade-off taken on a listener that binds loopback
by default.

## Content type and errors

Every response body is `application/json; charset=UTF-8`. An error has one shape:

```json
{ "error": { "code": "not_found", "message": "this admin surface serves GET /health, GET /ready and POST /lifecycle/{drain,fence,unfence,stop} only" } }
```

| Code | HTTP | When |
|------|------|------|
| `invalid_request` | 400 | A lifecycle body that is not empty or a JSON object, or whose `timeoutSeconds` is not an integer from 1 to 3600. |
| `not_supported_by_role` | 400 | `fence` or `unfence` on a role other than `ingest`. |
| `invalid_transition` | 409 | The signal is not allowed from the current lifecycle state (`drain` while `stopping`, `fence` while `stopping`, `unfence` from anything but `fenced`, or after a drain of the fenced node). |
| `busy` | 409 | `fence` while an operation that cannot be paused is running; the message names it and nothing has changed. Reserved: no operation is detected yet (see [Fence](#fence)). |
| `payload_too_large` | 413 | A lifecycle body over 1024 bytes. |
| `cross_origin` | 403 | A lifecycle POST that carries an `Origin` header. Browsers send one on every POST, so a web page on the node's host cannot stop or drain it. |
| `unsupported_media_type` | 415 | A non-empty lifecycle body that is not `application/json`. |
| `not_found` | 404 | An unknown path or method, including `POST /`. |
| `internal_error` | 500 | The health snapshot could not be read (a fault in the node, not a state of the chain). |
| `hook_failed` | 500 | A step of `fence` or `unfence`, or a drain hook, failed; the message names the step. |
| `timeout` | 504 | `fence` or `unfence` did not finish within its bound; the message names the state the node is left in. |

## `GET /health`

Always `200` while the process can answer, whatever its readiness: readiness is the `ready` field, so one probe gives
the whole picture.

```
curl -s localhost:8560/health
```

```json
{
  "role": "ingest", "chainKey": "sepolia", "chainId": 11155111,
  "head": { "number": 9123456, "hash": "0x6b..e1" },
  "finalized": { "number": 9123392, "hash": "0x2c..9a" },
  "sourceLag": 0, "ready": true, "fenced": false, "lifecycle": "running",
  "exportLag": null, "exportQueueDepth": null, "exportBufferBytes": null, "exportLastError": null,
  "exportState": null, "syncStopped": null,
  "version": "fukuii/v0.12.0/linux-amd64/openjdk-25", "timestamp": 1793490000000
}
```

| Field | Type | Present for | Meaning |
|-------|------|-------------|---------|
| `role` | string: `ingest`, `replica`, `archive`, `sim` | all | The process's role (`fukuii.role`). |
| `chainKey` | string | all | The chain it runs (`fukuii.chain`). |
| `chainId` | integer | all | The chain's chain id (not the network id). |
| `head` | `{ "number", "hash" }` | all | The best stored block. Both fields are `null` until there is one. |
| `finalized` | `{ "number", "hash" }` | all | ETH family: the fork choice's finalized block, `null` fields until the consensus client names one. ETC family: block 0 (only genesis is final). |
| `sourceLag` | integer or `null` | all | Blocks behind the source. On `ingest`: the best known peer height minus the head while syncing, `0` once synced, `null` when the node cannot tell. |
| `ready` | boolean | all | Readiness (below). |
| `fenced` | boolean | all | `true` only in the `fenced` lifecycle state. |
| `lifecycle` | `running`, `draining`, `fenced`, `stopping` | all | `running`; `draining` after a drain; `fenced` from the first step of a fence until an unfence, and from the start of a process whose datadir carries the fence; `stopping` once the process has begun to stop. |
| `exportLag`, `exportQueueDepth`, `exportBufferBytes` | integer or `null` | `ingest` only | The record exporter's figures; `null` until an exporter is installed. |
| `exportLastError` | string or `null` | `ingest` only | The exporter's last error. |
| `exportState` | `0` running, `1` halted, `2` fenced, or `null` | `ingest` only | The exporter's state. |
| `syncStopped` | string or `null` | `ingest` only | Why the sync has stopped; `null` while it has not. `ready` is false with it. One case is an archive that [waits for its operator](../runbooks/operating-modes.md#when-an-archive-stops-and-waits). |
| `retentionWindow` | `{ "fromBlock", "toBlock" }` or `null` | `replica`, `archive` only | The blocks a follower serves; `null` until the follower reports one. |
| `fault` | string or `null` | `replica`, `archive` only | The fault that halted the follower; `null` when healthy. |
| `seedBlock` | `{ "number", "hash" }` | `replica`, `archive` only | The block the follower was seeded from. |
| `version` | string | all | The client version. |
| `timestamp` | integer | all | When the snapshot was taken, in milliseconds since the epoch. |

A field is never left out because of state, only because of role: where a value is not known yet it is `null`. Hashes
are `0x`-prefixed lower-case hex.

## `GET /ready`

The status-code form of readiness, for a probe that cannot read JSON: `200` with `{"ready":true}` when `ready` is
true, `503` with the full health body when it is false.

## Readiness

`ready` is false whenever the lifecycle state is not `running`. Otherwise, by role:

| Role | `ready` is true when |
|------|----------------------|
| `ingest` | A best block is stored, **and** the head moved within `network.rpc.health.no-update-duration-threshold`, **and** the sync has not stopped, **and** (ETC family: at least one peer; ETH family: the Engine API is enabled and the consensus client has sent a `forkchoiceUpdated`, or at least one peer), **and** `sourceLag` is unknown or at most `fukuii.admin.ready-lag-blocks`. |
| `replica`, `archive` | A best block is stored **and** `sourceLag` is known and at most `ready-lag-blocks`. Never depends on peers: a follower has none. |
| `sim` | The follower it reads is ready **and** `sourceLag` is known and at most `ready-lag-blocks`. Never depends on peers. |

The same figures are exported as Prometheus gauges tagged with `role` and `chain`: see `app_fleet_*` in the
[metrics reference](../operations/metrics-reference.md).

## Lifecycle paths

All four take no body, or a JSON object. `{"timeoutSeconds": 20}` sets the bound of this signal in place of
`fukuii.admin.drain-timeout` (an integer from 1 to 3600); other fields are ignored. A body over 1024 bytes is refused
with `413`, and one that is not a JSON object with `400 invalid_request`.

### Fence

`POST /lifecycle/fence` (role `ingest` only, `400 not_supported_by_role` otherwise) stops the node from writing the
chain, durably: the fence is written to the datadir (`fleet.fenced`) and survives a restart. It is synchronous: it
answers `200` with the health body (`"fenced": true`, `"lifecycle": "fenced"`, `"ready": false`) once every step is
done. Every step is bounded by what is left of the signal's bound.

1. The state becomes `fenced` and the gates go up: transactions submitted over RPC, chain-writing RPC and the
   `engine_*` methods that move the chain answer `-32021 ingest is fenced`; the miner and stratum stop where enabled.
2. Where the Engine API is enabled, its listener closes after answering the requests in flight.
3. The state recovery refuses new requests.
4. The sync pauses (the block under way is finished), then the state recovery drains.
5. The chain-insert lock is taken and released (`pruning.mode = inmemory`: the state cache is persisted under it).
6. Registered fenceable hooks run.
7. `fleet.fenced` is written, synced.

It is allowed from `running`, `draining` and `fenced` (a second fence re-runs every step and answers `200`); from
`stopping` it answers `409 invalid_transition`. A step that fails answers `500 hook_failed`, and a fence that does not
finish within its bound `504 timeout`. Either way the node **stays fenced** with the marker not written (fail closed):
retry `fence`, or `unfence`. A restart before the marker is written comes back unfenced. Step 5 is not cut by the
bound once the state cache's write has begun, so its `504` can come later than the bound by the length of that write.

`409 busy` is reserved for a fence during an operation that cannot be paused (a checkpoint import, the combined
recovery scan, the Path-scheme publish). Its detection is a follow-up: today such a fence waits at step 4 and answers
`504` at its bound.

A process whose datadir carries `fleet.fenced` starts fenced, logs `starting FENCED: no import, no export, Engine API
not bound; POST /lifecycle/unfence to resume`, and starts no sync, no Engine API listener, no miner and no stratum
jobs until it is unfenced; nor does it import `fukuii.import-chain-file` (said at WARN). The crash repairs of the start
still run: they finish what a killed process left, on the datadir only, and fetch nothing. The Engine API port is not
bound, so a port already taken or a bad certificate there is found at the first unfence (`500`, marker written back),
and a TCP liveness probe on that port restart-loops a node that started fenced: probe `/health`. A fence asked while
the node starts leaves the miner and stratum to the first unfence.

`eth_syncing` on a fenced node answers in the paused sync's shape (`highestBlock` 0, `currentBlock` the head); read
`fenced` in `/health`.

### Unfence

`POST /lifecycle/unfence` (role `ingest` only) undoes a fence, from `fenced` only (`409 invalid_transition`
otherwise, and after a drain of the fenced node). In order: the marker is removed (synced); where the Engine API is
enabled a new listener is bound (a failed bind writes the marker back, stays fenced and answers `500 hook_failed`);
the gates come down; the state recovery reopens; the sync resumes (on a process that started fenced, it starts); the
miner and stratum start again where they ran; the fenceable hooks' unfence runs; the state becomes `running`, last.
It answers `200` with the health body. A step that fails answers `500`, and an unfence past its bound `504`; the node
stays fenced, and an unfence that got past removing the marker is rolled back to fully fenced (gates up, the miner and
stratum stopped, the Engine API listener closed, the sync paused, the state recovery refusing and drained, hooks fenced
again, the marker written back last with the fence's time), within 10 s more. A retry starts over. A part of the
roll-back that fails is logged at ERROR with what it left open.

### Drain and stop

```
curl -s -X POST localhost:8560/lifecycle/drain -d '{"timeoutSeconds": 20}'
```

**`drain`** answers `202` at once with the health body (`"lifecycle": "draining"`, `"ready": false`). From that moment:

- the JSON-RPC HTTP server answers `POST` requests (single and batch) and GraphQL with HTTP `503` and
  `{"jsonrpc":"2.0","error":{"code":-32000,"message":"node is draining"},"id":null}`;
- the JSON-RPC WebSocket server answers each new request and each `eth_subscribe` / `pool_subscribe` on an open
  connection with the same `-32000` error (in the frame, with the request's `id`); `eth_unsubscribe` and
  `pool_unsubscribe` still work;
- the IPC server answers each new request with the same error, and keeps the connection open;
- requests already in flight are answered, and the drain ends when none is left or after the bound, whichever comes
  first (a timeout is logged; nothing is cut);
- `/health`, `/readiness`, `/healthcheck` and `/buildinfo` on the JSON-RPC port, and the whole admin listener, keep
  answering.

A second `drain` answers `202` again. `drain` while `stopping` answers `409 invalid_transition`. A drain is not
undone: only `stop` follows it. On `ingest`, a drain also pauses the sync: the block under way is finished and none
starts. A drain of a `fenced` node answers `202` and the state stays `fenced`, but from then on JSON-RPC answers `503`
as above and `unfence` is refused.

**`stop`** is the same as SIGTERM, with the drain bound of the signal: it answers `202` at once with the health body
(`"lifecycle": "stopping"`), then, on a thread of its own, waits for the requests in flight (bounded as above), runs the
node's stop (the same steps as SIGTERM, each logged as `[SHUTDOWN]`) and exits the process, with status 0 when the
database closed and 1 when it did not. The connection may close before a client polls again. A second `stop` answers
`202` and starts nothing.

**SIGTERM** does the same drain first, then the stop. Its drain is bounded by `fukuii.admin.drain-timeout` but at most
half of `fukuii.shutdown-timeout` (15 s by default, so 7.5 s): each step of the stop is bounded by `shutdown-timeout`
and the orchestrator's grace period is sized for them, so the drain, the first of the steps, may not take a whole step's
budget. A node with no request in flight pays nothing. To give SIGTERM a longer drain, raise `shutdown-timeout` with
it; to drain longer than that, `drain` (or `stop` with `timeoutSeconds`) before the signal. Keep the grace period of
the orchestrator (`docker stop -t`, `TimeoutStopSec`) above the drain bound plus the stop.

## Security

- The listener binds `localhost` by default and has **no authentication and no TLS** in this release. Reach it from the
  host, from a sidecar, or with `docker exec`; do not publish the port.
- It is one of the node's listeners under the plaintext bind policy (`fukuii.tls`, see the
  [TLS runbook](../runbooks/tls-operations.md)): an `interface` that is not loopback **refuses the node's start**
  unless `fukuii.admin.allow-insecure-bind = true`. The node then logs a warning at every start naming the listener.
  `0.0.0.0` is not loopback. Do not set the flag on a network you do not control.
- It never serves chain RPC, `/metrics` or GraphQL, and every request is a handful of reads: no rate limit is needed
  on loopback.
- Turn it off with `fukuii.admin.enabled = false` (`-Dfukuii.admin.enabled=false`).
