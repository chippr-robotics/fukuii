# Contract: Mining event stream v1 (R1 → R2)

This contract is a public API. Additive fields keep `v = 1`; a removal or rename bumps `v`, and the node serves the
previous version for one release (FR-024). A contract fixture test in R1 pins the JSON below.

## Envelope

```json
{ "v": 1, "seq": "1842", "nodeId": "<hex>", "chainId": "61", "ts": 1796000000123, "type": "share.accepted", "body": { } }
```

- `seq` and `chainId` are decimal strings, because uint64 values exceed JSON number precision. `ts` is ms since
  epoch, as a number.
- `nodeId` is the node's P2P id, lowercase hex with no `0x` prefix.
- `(nodeId, seq)` is the idempotency key. `seq` is strictly increasing per node and never reused across restarts. Within
  one node's store, seqs are contiguous: the outbox gives each event committed the next seq, and nothing skips one. A
  store restarted from empty (moved aside) starts again from 1 under the same `nodeId`, so a consumer that sees `seq`
  go down for a `nodeId` must treat it as a new log. A gap a consumer can see is a prune (`-32050 gap`), never a hole.
- A page from `pool_events` that would skip a seq, or come back empty below the head, is the store's fault and is
  answered `-32603`, never served.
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
| `events.dropped` | `count, fromTs, toTs` (numbers: how many share and session events were refused, and the `ts` range they were made in) |

`remoteAddr` is present only when `stratum.events.include-remote-addr = true` (FR-027).

`session.*` and `share.*` events are written only when `stratum.events.shares = true` (B-845; default `false`). A
payout consumer turns it on: without it the store holds `block.*` events only, a few a day, which the found-block
tracker needs. A store switched on later starts its shares from that moment; there is no backfill.

`session.closed`'s `reason` is a closed set in v1. `abuse` covers every close the node decides against the miner: the
abuse policy's disconnect and ban, and the operator's `admin_stratumBan` and `admin_stratumKick` (and the TUI's
`stratum ban` and `stratum kick`, which call them). A consumer cannot tell the two apart from the event; the node's log
can. Planned for v2: a separate `operator` reason. v1 does not add it, because a consumer that reads the set as closed
would refuse the new value.

Deliberately absent: rounds, credits, balances, payouts (R2 concepts).

## Read API

Served on the `pool` namespace (`contracts/pool-rpc.md`).

- `pool_events(fromSeq: string, limit?: number ≤ 1000, default 100)` → `{ "events": [...], "nextSeq": "<string>", "oldestSeq": "<string>" }`.
  - `fromSeq` is inclusive.
  - Seqs start at 1; `fromSeq` `"0"` (or any seq below the first) means from the beginning.
  - `-32050 gap`, `data: { oldestSeq }`, means events were pruned: `fromSeq < oldestSeq` once retention has dropped
    something. Below `oldestSeq` on a log never pruned is served from `oldestSeq`, never a gap.
  - `fromSeq` is a decimal string within 0 and 9223372036854775807; a JSON number, or a larger value, is `-32602`. So is
    a `limit` below 1 or above 1000.
- `pool_subscribe("events", { fromSeq? })` over WebSocket streams the same envelopes.
  - With `fromSeq`, the server replays and then switches to live, with no gap and no duplicate at the switch. A reader
    that falls behind while it is still catching up reads the store again from where it is; it is never told lagging
    before it is live.
  - Without `fromSeq`, it streams live only, from about the subscribe point: an event committed as the subscription
    starts may or may not be sent. Dedupe by `(nodeId, seq)`.
  - A live consumer that falls behind the server's send buffer (`stratum.events.subscription-buffer`, 4096 events by
    default) is disconnected with `-32051 lagging`, and resumes with `pool_events`.
  - A connection holds at most 8 pool subscriptions; one more is answered `-32005 limit exceeded`, with no
    subscription.
  - Match the replies to requests by `id`. Drop a notification for a subscription id the consumer does not hold (one
    may arrive after `pool_unsubscribe` is sent).
  - The reply is the subscription id (`"0x1"`); each event is then a notification, the envelope as `result`:
    `{"jsonrpc":"2.0","method":"pool_subscription","params":{"subscription":"0x1","result":{ envelope }}}`. An error
    that ends the stream is a notification with `error` in place of `result`:
    - `-32051 lagging`, `data: { nextSeq }`: the events before it were all sent; the connection then closes. Resume
      from the last seq recorded + 1 (`nextSeq` is the first not sent).
    - `-32050 gap`, `data: { oldestSeq }`: a prune overtook a replay; the connection stays open.
    - `-32052`, `data: { reason: "stopping" }`: the node is stopping.
    - `-32052`, `data: { reason: "failed" }`: the event writer stopped on a fatal error; nothing more comes until the
      node restarts.
  - `-32052` with `data.reason` `"starting"` (events are on, and the node has not opened the event store yet, in the
    seconds after a start) or `"stopping"` is transient: retry with backoff. `"disabled"` and `"events-disabled"` are
    configuration, and permanent until the operator changes it. `"failed"` (the event writer stopped on a fatal
    error) is permanent until the node restarts; `pool_status`' `outbox.state` says `failed` then too.
  - A `fromSeq` whose events were pruned is answered `-32050 gap` at once, with no subscription; one below the first
    seq of a log never pruned replays from the beginning.
  - `pool_unsubscribe(id)` answers `true`, or `false` for an id the connection does not hold.

## Durability

- `block.found` and `block.status` are committed before they are published.
- Other events are group-committed (≤ 50 ms). An event is never served before it is committed, so a crash never
  creates a gap a consumer has seen (R-11).
- `share.*` and `session.*` events are at most once under overload: past `max-pending` events waiting for their commit
  (100,000), a new one is refused, not queued. The refused ones are counted, and the next commit carries an
  `events.dropped` with how many and when, under its own seq; `pool_status`' `outbox.dropped` is the total since the
  node started. A consumer that credits shares must treat an `events.dropped` as shares it cannot see.
- `block.found` and `block.status` are never refused or dropped. A block handed to import is told once (B-897), also
  where its session ended (the miner disconnected, was kicked or banned, timed out, or the server stopped) while the
  block was being verified. The tracker drops a second `block.found` for a block it already holds.
- Order within one session: a submit's `block.found` follows that submit's `share.accepted` (a higher seq: the
  outbox gives seqs in the order events are handed to it) while the session is open. That submit has no
  `share.accepted` where `events.shares = false`, or where its verification passed `verification.deadline` (the
  miner was answered busy, so a `share.rejected` with reason `busy` precedes the `block.found`). Where the session
  ended before its block's verification completed, that submit has no share event (the session that would judge it
  is gone, and share events are at most once), and its `block.found` may follow the session's `session.closed`.
- A node killed between a block's import and its `block.found` commit loses that event; a restart does not yet
  reconcile it from the chain (B-806).
