# Contract: `pool` JSON-RPC namespace and `admin` additions (R1)

`pool`:

- is off by default (not in `DefaultHttpWsApis`);
- is listed in `RpcExposureCheck.SensitiveNamespaces`, so a non-loopback HTTP/WS bind serving it logs a warning;
- can be granted by TLS identity rules (`KnownApis`).

**ETC/PoW only:** on an ETH-family chain, startup fails if `pool` is enabled on a transport or granted by a TLS
client-identity rule (FR-013). A rules file reloaded later is not checked again; `pool` there answers `-32052`, since
stratum cannot run on that chain.

| Method | Params | Result |
|---|---|---|
| `pool_status` | `[]` | `{ enabled, listeners: [{addr, tls, dialects}], sessions, workers, sharesPerMin, draining, currentJob: {jobId, height, clean, issuedAt}, soloCoinbases: {used, max}, outbox: {state, oldestSeq, nextSeq, healthy, dropped} }` |
| `pool_workers` | `[{ login?, limit?, offset? }]` | `[{ login, worker, sessions, accepted, stale, invalid, lastShareAt, shareDifficulty, hashrateEstimate }]` |
| `pool_foundBlocks` | `[{ fromHeight?, limit? }]` | `[{ blockHash, height, login, worker, status, depth, foundAt }]` |
| `pool_bans` | `[{ limit?, offset? }]` (`[]`: the defaults; params additive, B-832) | `[{ key ("ip:<addr>"\|"login:<addr>"), reason, until }]` |
| `pool_events` | see `events-v1.md` | |
| `pool_subscribe` / `pool_unsubscribe` | WebSocket only, see `events-v1.md` | subscription id / bool |

Seqs, `shareDifficulty` and `hashrateEstimate` are decimal strings; `lastShareAt`, `foundAt`, `until` and `issuedAt` are
epoch milliseconds; `currentJob` is `null` before the first job. `pool_foundBlocks`' `status` is `pending` until the
first checkpoint judges the block, then `canonical`, `uncle` or `orphaned`. `limit` defaults to 100 and is at most 1,000 (`pool_workers`, `pool_foundBlocks` and, since B-832, `pool_bans`; `offset` is at least 0, a pagination for `pool_workers` and `pool_bans`, which pages after sorting the bans soonest `until` first: an earlier caller that sent `[]` now gets the first 100 bans, not the whole table);
a param of the wrong shape is `-32602`, its message naming the param. `login` takes `0x` and 40 hex digits.
`pool_foundBlocks` has no list where the found-block tracker does not exist (it opens with the outbox): it answers `-32052` with the `data.reason` the events methods use (`events-disabled`, `starting`, `stopping`), never `[]` (B-833; before it answered `[]`).
`outbox` is `null` where `stratum.events.enabled = false`; `{ state: "starting" }` before the node opened the store,
`{ state: "stopping" }` once it let it go, and the full block in between, with `state: "open"`, or `state: "failed"`
(and `healthy: false`) once the writer stopped on a fatal error.
`listeners[].addr` is `host:port`, an IPv6 literal as `[v6]:port`. `outbox.healthy` is `false` once the event writer
stopped on a fatal error (nothing more is committed until a restart); `outbox.dropped` is a decimal string, the share and
session events refused at `max-pending` since the node started (`events-v1.md` § Durability).

`admin` additions:

| Method | Params | Result |
|---|---|---|
| `admin_stratumBan` | `[key, durationSeconds, reason?]` | `true` |
| `admin_stratumUnban` | `[key]` | `true`; `false` where the key was not banned |
| `admin_stratumKick` | `[sessionId]` | `true`; `false` where no session with that id is open (S8) |
| `admin_stratumDrain` | `[]` | `true`; `false` where it was drained already (S8) |
| `admin_stratumResume` | `[]` | `true`; `false` where it was not drained (S8) |

`key` is `ip:<IP literal>` (never resolved) or `login:<0x address>`; `durationSeconds` is 1 to 2,592,000 (30 days),
a JSON number or a `0x` hex quantity; `reason` is a string or `null`. Anything else is `-32602`, its message naming the
param. A ban closes the connections open that it covers; an IP ban refuses new connections and a login ban refuses the
login (error 24, message `Login banned`: the reason is logged, never sent to the miner). An IPv6 key covers its /64.
Bans are held in memory: they end at `until` or at a restart. The operator's bans are held apart from the policy's and
are never dropped for room; a ban by the policy never replaces or shortens one, and an operator's ban replaces the
policy's ban of the same key. An operator's ban applies to a whitelisted address too; the abuse policy bans only IP
addresses, never a login (S6).

`sessionId` is a session's id as `session.*` events carry it: 32 lowercase hex digits; anything else is `-32602`. A kick
closes the session after its queued replies are written, and its `session.closed` says `abuse`; the miner may connect
again at once (a ban keeps it out). A drain refuses new connections (counted
`stratum_connections_total{outcome="refused_drain"}`, and no strike against the address) and leaves the sessions open to
finish: for a planned restart behind a failover pair. It is held in memory: a restart, or `admin_stratumResume`, accepts
connections again. `pool_status`' `draining` (a boolean, added in S8) is true while it is drained. The TUI's
`stratum ban|unban|kick|drain|resume` (S8) call these same functions in process.

Errors:

- `-32050 gap` and `-32051 lagging` (events).
- `-32052` always carries `data: { reason }`:
  - `"disabled"`, message `stratum disabled`: any `pool_*` call while stratum is off returns this, except `pool_status`,
    which reports `enabled: false`; so do `admin_stratumBan`, `admin_stratumUnban`, `admin_stratumKick`,
    `admin_stratumDrain` and `admin_stratumResume`.
  - `"events-disabled"`, message `stratum events disabled`: with stratum on and `stratum.events.enabled = false`,
    `pool_events` and `pool_subscribe` answer this, and `pool_status`' `outbox` is `null`.
  - `"starting"`, message `stratum events starting: try again`: events are on and the node has not opened the event
    store yet (the seconds after a start, while the RPC already answers). Transient: retry.
  - `"stopping"`: the event store is closed, as the node stops (also the error that ends a stream then). Transient.
  - `"failed"`, message `stratum events failed: the event writer stopped; restart the node`: the writer stopped on a
    fatal error. Nothing more is committed; permanent until the node restarts. A stream open when the writer stops
    ends with this error, not `"stopping"`.
- `-32005 limit exceeded`: a ninth `pool_subscribe` on one WebSocket connection.
- `-32603`: the event store failed a read. The cause is logged at ERROR on the node; the caller gets the generic
  internal error.
- `-32020`: the node's role (spec 023 `RoleMethodPolicy`) does not serve the method. The `pool` namespace and every
  `admin_stratum*` method are served by the `ingest` role only; a `replica`, `archive` or `sim` node answers
  `-32020`, message `method <name> is not served by role <role>`, `data: { role, method }`, whether or not `pool` is
  in its configured APIs.
- `-32053 ban table full`: `admin_stratumBan` of a new key while 100,000 keys are banned by the operator (expired bans
  are purged first). A server-side limit, not a bad param: lift a ban with `admin_stratumUnban`, or wait for one to end.
