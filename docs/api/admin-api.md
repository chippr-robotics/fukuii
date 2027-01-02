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
  "sourceLag": 0, "ready": true, "notReady": [], "fenced": false, "lifecycle": "running",
  "exportLag": null, "exportQueueDepth": null, "exportBufferBytes": null, "exportLastError": null,
  "exportState": null, "syncStopped": null, "headAge": 7, "waived": [],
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
| `sourceLag` | integer or `null` | all | Blocks behind the source. On `ingest`: the best known peer height minus the head while syncing, `0` once synced, `null` when the node cannot tell. Behind a consensus client the source is the head that client named last, so `0` does not say that the client is alive: `notReady` does. |
| `ready` | boolean | all | Readiness (below). |
| `notReady` | list of `{ "code", "message" }` | all | Why `ready` is false, one entry per reason ([the codes](#why-a-node-is-not-ready)); empty when it is true. |
| `fenced` | boolean | all | `true` only in the `fenced` lifecycle state. |
| `lifecycle` | `running`, `draining`, `fenced`, `stopping` | all | `running`; `draining` after a drain; `fenced` from the first step of a fence until an unfence, and from the start of a process whose datadir carries the fence; `stopping` once the process has begun to stop. |
| `exportLag`, `exportQueueDepth`, `exportBufferBytes` | integer or `null` | `ingest` only | The record exporter's figures; `null` until an exporter is installed. |
| `exportLastError` | string or `null` | `ingest` only | The exporter's last error. |
| `exportState` | `0` running, `1` halted, `2` fenced, or `null` | `ingest` only | The exporter's state. |
| `syncStopped` | string or `null` | `ingest` only | Why the sync has stopped; `null` while it has not. `ready` is false with it. One case is an archive that [waits for its operator](../runbooks/operating-modes.md#when-an-archive-stops-and-waits). |
| `headAge` | integer or `null` | `ingest` only | Seconds since the head block's own timestamp. |
| `waived` | list of `{ "code", "message" }` | `ingest` only | What the strict rules would refuse for, where [they are not in force](#strict-or-as-before). |
| `retentionWindow` | `{ "fromBlock", "toBlock" }` or `null` | `replica`, `archive` only | The blocks a follower serves; `null` until the follower reports one. |
| `fault` | string or `null` | `replica`, `archive` only | The fault that halted the follower; `null` when healthy. |
| `seedBlock` | `{ "number", "hash" }` | `replica`, `archive` only | The block the follower was seeded from. |
| `version` | string | all | The client version. |
| `timestamp` | integer | all | When the snapshot was taken, in milliseconds since the epoch. |

A field is never left out because of state, only because of role: where a value is not known yet it is `null`. Hashes
are `0x`-prefixed lower-case hex.

## `GET /ready`

The status-code form of readiness, for a probe that cannot read JSON: `200` with `{"ready":true}` when `ready` is
true (and the list `waived`, where it is not empty), `503` with the full health body when it is false.

## Readiness

`ready` is false whenever the lifecycle state is not `running`. Otherwise, by role:

| Role | `ready` is true when |
|------|----------------------|
| `ingest` | A best block is stored, **and** it is [young enough](#how-old-the-head-may-be), **and** the sync has not stopped, **and** `sourceLag` is at most `fukuii.admin.ready-lag-blocks`, **and** the node is fed: where the Engine API is enabled, its consensus client calls, and its fork choices are followed; elsewhere there is at least one peer. |
| `replica`, `archive` | A best block is stored **and** `sourceLag` is known and at most `ready-lag-blocks`. Never depends on peers: a follower has none. |
| `sim` | The follower it reads is ready **and** `sourceLag` is known and at most `ready-lag-blocks`. Never depends on peers. |

These are the strict rules. An `ingest` node whose Engine API listens on an address that is not loopback goes [by those of
1.0.x](#strict-or-as-before), unless it is set otherwise.

### How old the head may be

The head's age, by its block's own timestamp, decides whether an `ingest` node is ready. It survives a restart and a
pause. The limit is the chain's:

| Chain | Limit | Why |
|-------|-------|-----|
| Ethereum mainnet | 48 seconds | Three slots missed in a row. At 1 % of slots missed, a healthy node meets it about once in 140 days. |
| Other chains with a consensus client | 2 minutes | Nine slots missed in a row: test networks miss many (Sepolia one in seven when this was measured). |
| ETC | 4 minutes | Gaps vary on proof of work. With 13 s on average, a healthy node meets it once in some decades; five block times (65 s) would be met 45 times a day. |
| Mordor, other proof-of-work chains | 10 minutes | Mordor's gaps grow several times over when a miner leaves. |
| `gorgoroth`, `hive`, `test` | Not judged | The chain moves when somebody moves it. |

`fukuii.network.rpc.health.max-head-age` sets another limit, and `0` switches it off, for a network that may stand
still. **A chain that stands still makes its nodes not ready**: a node cannot tell it from a chain whose blocks it is
not told of. The reason says so. `no-update-duration-threshold` (30 minutes) still applies beside it: raise that too
where a chain may stand still for longer.

The age is measured with the clock of the machine, and no other number here is. A clock that is wrong makes a young
head look old, or an old one young: the message of `head_old` gives the time that the machine believes. Keep it
synchronised.

Behind a consensus client, the same limit is how long the client may be silent or send no fork choice, and its fork
choices may be answered with anything but `VALID` for 24 seconds (two slots). With `max-head-age = 0` the 24 seconds
still count, and so does a client that has called and whose fork choices were never followed. Its silence does not: a
client of a chain that stands still has nothing to send, and the two look the same. It is named as a reason once the
head has stood still for 30 minutes, which refuses by itself.

A node that was not ready is ready again when nothing has been wrong for `fukuii.network.rpc.health.ready-after` (30
seconds), so that it does not go in and out of a load balancer with every block. A node on which nothing is wrong when
it starts is ready at once.

### Why a node is not ready

`notReady` gives each reason as a `code`, which does not change between releases, and a `message` to read. The
log of an `ingest` node says its state once after the start, and each change of it or of the reasons: WARN when it is
not ready, INFO when it is.

| Code | Role | Meaning |
|------|------|---------|
| `lifecycle` | all | Draining, fenced or stopping |
| `no_head` | all but `sim` | No block is stored |
| `sync_stopped` | `ingest` | The sync has stopped; `syncStopped` says why |
| `sync_silent` | `ingest` | The sync controller does not answer |
| `no_peers` | `ingest`, no consensus client | No peer is connected |
| `consensus_client_silent` | `ingest`, Engine API on | The consensus client has never called, or made no engine call for longer than the limit. A count of requests refused for their JWT is added |
| `no_fork_choice` | `ingest`, Engine API on | It calls, and sends no fork choice, or none was followed yet |
| `fork_choice_refused` | `ingest`, Engine API on | The node has not followed its fork choices for two slots: blocks are missing, or the state is being repaired |
| `head_old` | `ingest` | The head is older than the limit |
| `head_not_advancing` | `ingest` | The head did not change within `no-update-duration-threshold` |
| `behind` | all | `sourceLag` is above `ready-lag-blocks` |
| `lag_unknown` | all | `sourceLag` should be known and is not |
| `follower_not_ready` | `sim` | The follower it reads is not ready |
| `settling` | `ingest` | Nothing is wrong now, and `ready-after` is not over |

### Probes

- **Liveness**: `GET /health`. It is 200 while the process answers. Never restart a node because `/ready` refuses: a
  restart brings no consensus client and no peers, and a node that syncs would be restarted for ever.
- **Readiness**: `GET /ready`, or `GET /readiness` of the JSON-RPC port, which refuses for the same reasons and also
  without a peer.

**A stall of the chain takes every node out at once.** All nodes of a chain see the same old head, so when the chain
itself stands still, or the consensus clients share one fault, all nodes behind a load balancer stop being ready within
seconds of each other, and the balancer has no target. If old answers are better than none there, set it to fall back
to nodes that are not ready (many call it panic mode), or raise `max-head-age`.

### Strict or as before

A node behind a consensus client follows no chain without it. Where the client reaches the node only through something
that leaves out nodes that are not ready (a Kubernetes Service, a proxy with a readiness check), a node that is refused
for being behind loses its client, and can then never be ready again. So `fukuii.network.rpc.health.strict-ready`
decides whether the rules above are in force:

| Value | Rules |
|-------|-------|
| `auto` (default) | Strict, unless the Engine API is on and listens on an address that is not loopback. There, as before. |
| `on` | Strict. |
| `off` | As before. |

**As before** means the codes of 1.0.x. `/ready` is `503` while the node is drained, fenced or stopping, no block is
stored, the sync has stopped or does not answer, the head has not changed for `no-update-duration-threshold` (30
minutes), the node is known to be more than `ready-lag-blocks` behind, or it has neither a peer nor ever followed a fork
choice since its start. `/readiness` is `503` without a peer or a stored block, after the same 30 minutes, and when the
sync has stopped; and, other than in 1.0.x, while the node is drained, fenced or stopping. `ready-after` does not apply.
What the strict rules would add is in `waived`, and with `auto` the log says so once, with what to set.

| Setup | What `auto` does | What to set |
|-------|------------------|-------------|
| Proof of work, or a follower: no Engine API | Strict | Nothing |
| Node and client on one host, Engine API on `localhost` (packages, the shipped confs) | Strict | Nothing |
| Node and client as two containers in one pod, Engine API on `localhost` | Strict | Nothing |
| One Compose network, Engine API on `0.0.0.0` | As before | `on`: Compose does not go by readiness. The stacks in `ops/barad-dur/eth` and `ops/barad-dur/sepolia` have it |
| Client on another host, by the node's own address | As before | `on` |
| Kubernetes, client in another pod, by a Service | As before | First the Service below, then `on` |
| Client through a proxy or a load balancer | As before | Turn the readiness check off for port 8551, then `on` |
| Engine API on `localhost`, and a sidecar or a proxy on the same host passes it on | **Strict: `auto` cannot see the proxy** | `off`, until the client reaches the proxy whatever the node's readiness |

The Engine API port of a node in Kubernetes needs a Service of its own:

```yaml
apiVersion: v1
kind: Service
metadata:
  name: fukuii-engine
spec:
  selector: { app: fukuii }
  publishNotReadyAddresses: true
  ports:
    - { name: engine, port: 8551 }
```

Do not set `publishNotReadyAddresses` on a Service that also has the JSON-RPC port: it would send requests to nodes that
are not ready. A Service for P2P may have it.

**For an orchestrator**: under the strict rules a standby `ingest` is not ready until a consensus client drives it, so
point the client at it first and then wait. Under the rules as before it is ready with one peer, and `200` does not say
that it is at the head: read `waived` and `headAge` in `/health`.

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
5. The chain-insert lock is taken and released.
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
