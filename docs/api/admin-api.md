# Admin API

Every Fukuii process serves a small HTTP surface for the system that runs it: an orchestrator, a load balancer's
health probe, a monitoring agent. It answers one question the same way on every role, **is this node healthy, and is it
ready to be used?**

This is the operator's copy of the admin contract of spec 023 (`specs/023-fleet-topology/contracts/admin-api.md`).
This release serves the two read-only paths below. The lifecycle paths (drain, fence, unfence, stop) are not served
yet; they answer `404 not_found` and arrive in a later release.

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

Plain HTTP, one listener per process, started before the P2P and JSON-RPC listeners and closed last when the process
stops, so a node that is starting or stopping can still be observed.

If the port cannot be bound, the node refuses to start with `Refusing to start: the admin server cannot bind ...`.

## Content type and errors

Every response body is `application/json; charset=UTF-8`. An error has one shape:

```json
{ "error": { "code": "not_found", "message": "this admin surface serves GET /health and GET /ready only" } }
```

| Code | HTTP | When |
|------|------|------|
| `not_found` | 404 | An unknown path or method, including every `POST`. |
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
| `lifecycle` | `running`, `draining`, `fenced`, `stopping` | all | This release reports `running`, and `stopping` once the process has begun to stop. |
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

`POST /lifecycle/drain`, `/lifecycle/fence`, `/lifecycle/unfence` and `/lifecycle/stop` are coming in a later release.
Until then they answer `404 not_found`, as every other path does.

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
