# Contract: Mining event stream v1 (R1 → R2)

This contract is a public API. Additive fields keep `v = 1`; a removal or rename bumps `v`, and the node serves the
previous version for one release (FR-024). A contract fixture test in R1 pins the JSON below.

## Envelope

```json
{ "v": 1, "seq": "1842", "nodeId": "<hex>", "chainId": "61", "ts": 1796000000123, "type": "share.accepted", "body": { } }
```

- `seq` and `chainId` are decimal strings, because uint64 values exceed JSON number precision. `ts` is ms since
  epoch, as a number.
- `(nodeId, seq)` is the idempotency key. `seq` is strictly increasing per node and never reused across restarts.
- Across nodes there is no total order. Consumers order by `(body.height, ts)` where a cross-node order is needed.

## Bodies

Difficulties and wei are decimal strings. Addresses and hashes are `0x`-lowercase hex.

| `type` | Body fields |
|---|---|
| `session.opened` | `sessionId, dialect ("ethproxy"\|"es1"), login, worker, mode ("solo"\|"pool"), remoteAddr?` |
| `session.closed` | `sessionId, reason ("client"\|"idle"\|"abuse"\|"shutdown"\|"error")` |
| `share.accepted` | `sessionId, login, worker, jobId, height, shareDifficulty, networkDifficulty, blockCandidate` |
| `share.rejected` | `sessionId, login, worker, jobId, height?, reason ("stale"\|"duplicate"\|"low-difficulty"\|"invalid"\|"malformed"\|"busy")` |
| `block.found` | `blockHash, height, sealHash, nonce, mixHash, coinbase, sessionId, login, worker` |
| `block.status` | `blockHash, height, status ("canonical"\|"uncle"\|"orphaned"), depth, includedIn?` (`includedIn` = the nephew's hash when `uncle`) |

`remoteAddr` is present only when `stratum.events.include-remote-addr = true` (FR-027).

Deliberately absent: rounds, credits, balances, payouts (R2 concepts).

## Read API

Served on the `pool` namespace (`contracts/pool-rpc.md`).

- `pool_events(fromSeq: string, limit: number ≤ 1000)` → `{ "events": [...], "nextSeq": "<string>", "oldestSeq": "<string>" }`.
  - `fromSeq` is inclusive.
  - If `fromSeq < oldestSeq`: error `-32050 gap` with `data: { oldestSeq }`.
- `pool_subscribe("events", { fromSeq? })` over WebSocket streams the same envelopes.
  - With `fromSeq`, the server replays and then switches to live, with no gap and no duplicate at the switch.
  - Without `fromSeq`, it streams live only.
  - A consumer that falls behind the server's send buffer is disconnected with `-32051 lagging`, and resumes with
    `pool_events`.

## Durability

- `block.found` and `block.status` are committed before they are published.
- Other events are group-committed (≤ 50 ms). An event is never served before it is committed, so a crash never
  creates a gap a consumer has seen (R-11).
