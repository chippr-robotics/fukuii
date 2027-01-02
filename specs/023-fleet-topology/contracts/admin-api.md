# Contract: admin HTTP surface (FR-004, FR-005, FR-009)

**Listener**: `fukuii.admin.interface:fukuii.admin.port`, default `localhost:8560`, plain HTTP, one per process.
Served by `admin.AdminHttpServer` (Pekko HTTP), started in `BaseNode.start()` before the JSON-RPC servers and stopped
last in `shutdown` so a stopping process can still be observed. **It never serves chain JSON-RPC** (FR-009): a `POST /`
with a JSON-RPC body answers `404`.

**Content type**: `application/json; charset=UTF-8` for every response body. Errors use one envelope:

```json
{ "error": { "code": "<string code>", "message": "<human text>" } }
```

| Error code (string) | HTTP | When |
| --- | --- | --- |
| `not_supported_by_role` | 400 | `fence`/`unfence` on a role other than `ingest` |
| `invalid_transition` | 409 | the signal is not allowed from the current lifecycle state (data-model §2) |
| `timeout` | 504 | a synchronous signal did not complete inside its bound (`fence` waits for the Engine API close and the marker sync; bound = `fukuii.admin.drain-timeout`) |
| `invalid_request` | 400 | a lifecycle body that is not empty or a JSON object, or whose `timeoutSeconds` is not an integer from 1 to 3600 (added by S5a: the table named no code for a malformed body) |
| `payload_too_large` | 413 | a lifecycle body over 1024 bytes (added by S5a) |
| `cross_origin` | 403 | a lifecycle POST that carries an `Origin` header: a browser sent it (a web page or DNS rebinding against the loopback listener; added by S5a after prism's review) |
| `unsupported_media_type` | 415 | a non-empty lifecycle body that is not `application/json` (added by S5a) |
| `busy` | 409 | `fence` while a named operation that cannot be paused is running (checkpoint import, the combined recovery scan, the Path publish); the message names it and nothing has changed (added by S5b-4, B-824; B-860: each of the three marks itself while it runs, and a fence asked meanwhile is refused before step 1; work that starts after that check is waited for at step 4) |
| `hook_failed` | 500 | a `fence` or `unfence` step failed; the message names the step (added by S5b-4) |
| `not_found` | 404 | unknown path or method |

## Paths

### `GET /health`

Always `200` while the process can answer, whatever its readiness (readiness is the `ready` field, so one probe
gives Orbita the whole picture). Body: the health shape of [data-model.md §3](../data-model.md) exactly.

```
curl -s localhost:8560/health
→ 200 { "role": "replica", "chainKey": "mordor", "chainId": 63, "head": {...}, "finalized": {"number": 0, "hash": "0x…"},
        "sourceLag": 3, "ready": true, "fenced": false, "lifecycle": "running",
        "retentionWindow": { "fromBlock": 1200000, "toBlock": 1206400 }, "fault": null,
        "seedBlock": { "number": 1200000, "hash": "0x…" }, "version": "…", "timestamp": … }
```

Follower roles (`replica`, `archive`) carry `fault` (string or `null`: the follower fault name) and `seedBlock`
(`{number, hash}`) beside `retentionWindow`. `ingest` carries `exportLag`, `exportQueueDepth`, `exportBufferBytes`,
`exportLastError` and `exportState` (integer: `0` running, `1` halted, `2` fenced), and since spec 018 T358 (B-1149,
additive) `syncStopped` (string or `null`: why the sync has stopped) and since B-1336 (additive) `headAge` (integer or
`null`: seconds since the head block's timestamp) and `waived` (a list like `notReady`: what the strict rules would
refuse for where `strict-ready` does not put them in force; also in the 200 of `/ready` where it is not empty). Every role carries `notReady` since B-1336 (additive): a list of
`{code, message}`, empty when `ready` is true; the codes are in `docs/api/admin-api.md`. Definitions: data-model.md §3.

### `GET /ready`

Status-code form of readiness for probes that cannot parse JSON: `200` with `{"ready":true}` when `ready` is true,
`503` with the full health body when false. Semantics identical to the `ready` field.

### `POST /lifecycle/drain`

Role: all. From `Running` → `Draining`: readiness turns false immediately; the JSON-RPC HTTP/WS/IPC servers answer
new requests with HTTP `503` (`{"jsonrpc":"2.0","error":{"code":-32000,"message":"node is draining"},"id":null}`)
while in-flight requests complete; on `ingest`, `SyncProtocol.Pause` is sent (the block being imported finishes, no
new import starts). Returns `202` immediately with the health body (`lifecycle: "draining"`). Idempotent from
`Draining` (`202`). From `Fenced`: allowed (`202`, state stays `Fenced` but readiness was already false and RPC
starts answering 503). From `Stopping`: `409`. A drain of a fenced node is not undone either: `unfence` after it
answers `409 invalid_transition` (S5b-4, B-824), so only `stop` follows.

Optional body: `{ "timeoutSeconds": 20 }` overrides `fukuii.admin.drain-timeout` for this drain (used by `stop`).

### `POST /lifecycle/fence`

Role: **`ingest` only** (`400 not_supported_by_role` otherwise). From `Running` or `Draining` → `Fenced`. Synchronous;
the response is sent after step 8 below, or `500`/`504`. Every bound is `fukuii.admin.drain-timeout`. The order was
amended on 2026-12-11 (B-824, `s5b-fence-impact.md`): on an ETH ingest the Engine API is the main importer, and
`SyncProtocol.Pause` does not stop it, so it closes before the hooks run.

1. in-memory state → `Fenced`, and the gates go up at this instant: transactions refused with -32021 (forwarded ones
   too); chain-writing RPC (`testing_*`, `test_*`, `admin_importChain`, mining methods) refused; Engine API methods
   answer a JSON-RPC error (never `INVALID` or `SYNCING`); ETC: mining and the stratum JobManager stop;
2. ETH family (Engine API enabled): the Engine API listener closes gracefully: requests in flight complete, keep-alive
   connections close, then the listener's system stops; ETC: nothing to close;
3. state recovery is quiesced (new requests refused here; its queue drained and a running recovery awaited after
   step 4, so a recovery the sync was waiting for is not cut);
4. `SyncProtocol.Pause` to `SyncController`: a controller-level gate (self-triggered work is stashed, background
   workers stop, a SNAP or heal child stops as a crash would), answered `Paused` after the import lock is free;
5. test-mode block imports (`test_importRawBlock`, `test_mineBlocks`) admitted before step 1 are awaited, head move
   included (B-876: each block takes the lock alone and the head settles outside it); then the chain-insert lock is
   taken and released (no writer is inside it); both share the step's bound;
6. every registered fenceable hook runs in registration order (025's exporter persists its export position at the
   last committed block; 025 FR-004);
7. `fleet.fenced = <epoch ms>` written in one synced batch (vault-reviewed);
8. health reports `fenced: true`, `lifecycle: "fenced"`, `ready: false`.

**A failure fails closed** (user decision, 2026-12-11): a step that fails or exceeds the bound leaves the process
`Fenced` in memory with the marker **not** written, and the answer is `500 hook_failed` or `504 timeout`. Nothing is
rolled back: a partial rollback would leave a node that reports `running` with sync paused or the Engine API closed.
The operator retries `fence` (idempotent from `Fenced`, it re-runs the steps not done) or calls `unfence`. A crash
mid-fence restarts unfenced (no marker), so Orbita re-fences before repointing the CL.

Returns `200` with the health body. Idempotent from `Fenced` (`200`). After a restart the process comes up in
`Fenced` (marker present): no sync, no Engine API listener, no export, no chain-file import, admin surface up. The
start-up crash repairs (`RepairsAtStart`, `LoadGenesisData`, `RecordDatadirChain`, `RepairStoredBodies`,
`DeriveHistoryRange`) still run on a fenced start (S5b-4 review, vault W4): they finish what a killed process left, on
the datadir only, and fetch nothing from the network; skipping them would leave the datadir inconsistent. A fenceable
hook's `onUnfence` (025's exporter) must therefore check its saved position against the chain before it resumes.

### `POST /lifecycle/unfence`

Role: `ingest` only. From `Fenced` → `Running`, in order: state recovery drained if it still refuses requests (a
retried fence that failed between steps 3 and 4b); marker removed (synced batch); a new Engine API listener bound
around the same controller (ETH family; a failed bind re-writes the marker, stays `Fenced` and answers `500`); the
payload-build state cleared and the gates lifted; state recovery reopened; `SyncProtocol.Resume` (a `Start` on a process
that started fenced); mining and the stratum JobManager restored (on a process that started fenced, started for the
first time); fenceable hooks' `onUnfence` (025's exporter resumes from its position); state → `Running`, last.
Returns `200` with the health body. From any other state, and after a drain of the fenced node: `409
invalid_transition`. A step that fails answers `500 hook_failed` or `504 timeout` and leaves the node `Fenced`, and
fenced in fact (S5b-4 review, vault W2/W3, forge N1): an unfence that got past the marker's removal is rolled back in
the fence's order, each part only where the unfence reached the step that opened it (gates up and mining quiesced,
Engine API closed, state recovery refusing, sync paused, state recovery drained, hooks' `onFence`), and the marker is
written back last, with the original `fencedAt`, whatever failed before it; the roll-back is bounded by 10 s past the
unfence's own bound, the timeout's path included. A retry starts over.

Orbita decides when to unfence (DC-3/DC-4); fukuii only guarantees that nothing is imported or exported between
`fence` and `unfence`, across restarts.

### `POST /lifecycle/stop`

Role: all. Equivalent to SIGTERM: `drain` (bounded by `fukuii.admin.drain-timeout`, or the body's
`timeoutSeconds`), then the existing shutdown sequence (`BaseNode.shutdown`, `StdNode.scala:319-362`) and process
exit code 0. Returns `202` immediately with the health body (`lifecycle: "stopping"`); the connection may close before
a client re-polls. Idempotent.

### `SIGTERM`

Mapped to `drain` then `stop` with the configured timeouts (FR-009), through the JVM shutdown hook that
`ShutdownHookBuilder` already registers (`NodeBuilder.scala:1247-1249`). `SIGKILL` is not handled; a fenced process
killed mid-fence before step 5 restarts unfenced (research D-5 explains why the marker is written last).

## Method summary

| Method | Path | Roles | Sync | Success | Errors |
| --- | --- | --- | --- | --- | --- |
| GET | `/health` | all | — | 200 health body | — |
| GET | `/ready` | all | — | 200 `{"ready":true}` / 503 health body | — |
| POST | `/lifecycle/drain` | all | async | 202 health body | 409 |
| POST | `/lifecycle/fence` | ingest | sync | 200 health body | 400, 409 (`invalid_transition`, `busy`), 500 (hook failed), 504 |
| POST | `/lifecycle/unfence` | ingest | sync | 200 health body | 400, 409, 500 (hook failed, bind failed), 504 |
| POST | `/lifecycle/stop` | all | async | 202 health body | — |
| any | anything else | — | — | — | 404 |

## Security

- Binds `localhost` by default; `ConfigValidator` warns when `fukuii.admin.interface` is not a loopback address and
  the runbook forbids exposing the port. Orbita reaches it through the container loopback (sidecar or `docker exec`)
  in the first release.
- No authentication on loopback. If the interface is ever made non-loopback, authentication (JWT as the Engine API
  uses, or mTLS) must be added first; this is a documented precondition, not a TODO.
- The admin port never serves chain RPC, `/metrics` (that stays on the metrics port) or GraphQL.
- Rate limiting is unnecessary on loopback; every handler is O(1) reads plus one `GetStatus` ask.
