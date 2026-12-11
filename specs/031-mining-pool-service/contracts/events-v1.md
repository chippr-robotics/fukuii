# Contract: Mining event stream v1 (R1 → R2)

This contract is a public API. Additive fields keep `v = 1`; a removal or rename bumps `v`, and the node serves the
previous version for one release (FR-024). A contract fixture test in R1 pins the JSON below.

## Envelope

```json
{ "v": 1, "seq": "1842", "nodeId": "<hex>", "chainId": "61", "ts": 1796000000123, "type": "share.accepted", "body": { } }
```

- `seq` and `chainId` are decimal strings, because uint64 values exceed JSON number precision. `ts` is ms since
  epoch, as a number.
- `(nodeId, seq)` is the idempotency key. `seq` is strictly increasing per node and never reused across restarts. It is
  not guaranteed contiguous: a consumer resumes from the last seq it recorded + 1 and takes the next one served, never
  waiting for a seq that may not exist.
- Across nodes there is no total order. Consumers order by `(body.height, ts)` where a cross-node order is needed.

## Bodies

Difficulties and wei are decimal strings. Addresses and hashes are `0x`-lowercase hex.

| `type` | Body fields |
|---|---|
| `session.opened` | `sessionId, dialect ("ethproxy"\|"es1"), login, worker, mode ("solo"\|"pool"), remoteAddr?` |
| `session.closed` | `sessionId, reason ("client"\|"idle"\|"abuse"\|"shutdown"\|"error")` |
| `share.accepted` | `sessionId, login, worker, jobId, height, shareDifficulty, networkDifficulty, blockCandidate` |
| `share.rejected` | `sessionId, login, worker, jobId?, height?, reason ("stale"\|"duplicate"\|"low-difficulty"\|"invalid"\|"malformed"\|"busy")` (`jobId` and `height` absent where the submit names no job the session keeps) |
| `block.found` | `blockHash, height, sealHash, nonce, mixHash, coinbase, sessionId, login, worker` |
| `block.status` | `blockHash, height, status ("canonical"\|"uncle"\|"orphaned"), depth, includedIn?` (`includedIn` = the nephew's hash when `uncle`) |

`remoteAddr` is present only when `stratum.events.include-remote-addr = true` (FR-027).

Deliberately absent: rounds, credits, balances, payouts (R2 concepts).

## Read API

Served on the `pool` namespace (`contracts/pool-rpc.md`).

- `pool_events(fromSeq: string, limit?: number ≤ 1000, default 100)` → `{ "events": [...], "nextSeq": "<string>", "oldestSeq": "<string>" }`.
  - `fromSeq` is inclusive.
  - If `fromSeq < oldestSeq`: error `-32050 gap` with `data: { oldestSeq }`.
- `pool_subscribe("events", { fromSeq? })` over WebSocket streams the same envelopes.
  - With `fromSeq`, the server replays and then switches to live, with no gap and no duplicate at the switch.
  - Without `fromSeq`, it streams live only.
  - A consumer that falls behind the server's send buffer is disconnected with `-32051 lagging`, and resumes with
    `pool_events`.
  - The reply is the subscription id (`"0x1"`); each event is then a notification, the envelope as `result`:
    `{"jsonrpc":"2.0","method":"pool_subscription","params":{"subscription":"0x1","result":{ envelope }}}`. An error
    that ends the stream is a notification with `error` in place of `result`:
    - `-32051 lagging`, `data: { nextSeq }`: the events before it were all sent; the connection then closes. Resume
      from the last seq recorded + 1 (`nextSeq` is the first not sent).
    - `-32050 gap`, `data: { oldestSeq }`: a prune overtook a replay; the connection stays open.
    - `-32052`: the node is stopping.
  - A `fromSeq` below `oldestSeq` is answered `-32050 gap` at once, with no subscription.
  - `pool_unsubscribe(id)` answers `true`, or `false` for an id the connection does not hold.

## Durability

- `block.found` and `block.status` are committed before they are published.
- Other events are group-committed (≤ 50 ms). An event is never served before it is committed, so a crash never
  creates a gap a consumer has seen (R-11).
