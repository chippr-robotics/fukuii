# Admin API

Every Fukuii process serves a small HTTP surface for the system that runs it: an orchestrator, a load balancer's
health probe, a monitoring agent. It answers one question the same way on every role, **is this node healthy, and is it
ready to be used?**

This is the operator's copy of the admin contract of spec 023 (`specs/023-fleet-topology/contracts/admin-api.md`).
This release serves the two read-only paths below and two lifecycle signals, `drain` and `stop`. `fence` and
`unfence` are not served yet; they answer `404 not_found` and arrive in a later release.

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

## Content type and errors

Every response body is `application/json; charset=UTF-8`. An error has one shape:

```json
{ "error": { "code": "not_found", "message": "this admin surface serves GET /health, GET /ready, POST /lifecycle/drain and POST /lifecycle/stop only" } }
```

| Code | HTTP | When |
|------|------|------|
| `invalid_request` | 400 | A lifecycle body that is not empty or a JSON object, or whose `timeoutSeconds` is not an integer from 1 to 3600. |
| `invalid_transition` | 409 | The signal is not allowed from the current lifecycle state (`drain` while `stopping`). |
| `payload_too_large` | 413 | A lifecycle body over 1024 bytes. |
| `cross_origin` | 403 | A lifecycle POST that carries an `Origin` header. Browsers send one on every POST, so a web page on the node's host cannot stop or drain it. |
| `unsupported_media_type` | 415 | A non-empty lifecycle body that is not `application/json`. |
| `not_found` | 404 | An unknown path or method, including `POST /` and `POST /lifecycle/fence` and `/unfence`. |
| `internal_error` | 500 | The health snapshot could not be read (a fault in the node, not a state of the chain). |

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
  "exportState": null,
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
| `lifecycle` | `running`, `draining`, `fenced`, `stopping` | all | `running`; `draining` after a drain; `stopping` once the process has begun to stop. `fenced` is not reachable yet. |
| `exportLag`, `exportQueueDepth`, `exportBufferBytes` | integer or `null` | `ingest` only | The record exporter's figures; `null` until an exporter is installed. |
| `exportLastError` | string or `null` | `ingest` only | The exporter's last error. |
| `exportState` | `0` running, `1` halted, `2` fenced, or `null` | `ingest` only | The exporter's state. |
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

`POST /lifecycle/fence` and `/lifecycle/unfence` are coming in a later release. Until then they answer `404 not_found`,
as every other path does.

### Drain and stop

`POST /lifecycle/drain` and `POST /lifecycle/stop` take no body, or a JSON object. `{"timeoutSeconds": 20}` sets the
drain bound for this signal in place of `fukuii.admin.drain-timeout` (an integer from 1 to 3600); other fields are
ignored. A body over 1024 bytes is refused with `413`, and one that is not a JSON object with `400 invalid_request`.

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
undone: only `stop` follows it. **In this release a drain does not pause block import**; that comes with `fence`
(the block under way is finished and none starts) in a later release.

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
