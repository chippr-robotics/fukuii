# Contract: `pool` JSON-RPC namespace and `admin` additions (R1)

`pool`:

- is off by default (not in `DefaultHttpWsApis`);
- is listed in `RpcExposureCheck.SensitiveNamespaces`, so a non-loopback HTTP/WS bind serving it logs a warning;
- can be granted by TLS identity rules (`KnownApis`).

**ETC/PoW only:** on an ETH-family chain, startup fails if `pool` is enabled (FR-013).

| Method | Params | Result |
|---|---|---|
| `pool_status` | `[]` | `{ enabled, listeners: [{addr, tls, dialects}], sessions, workers, sharesPerMin, currentJob: {jobId, height, clean, issuedAt}, soloCoinbases: {used, max}, outbox: {oldestSeq, nextSeq} }` |
| `pool_workers` | `[{ login?, limit?, offset? }]` | `[{ login, worker, sessions, accepted, stale, invalid, lastShareAt, shareDifficulty, hashrateEstimate }]` |
| `pool_foundBlocks` | `[{ fromHeight?, limit? }]` | `[{ blockHash, height, login, worker, status, depth, foundAt }]` |
| `pool_bans` | `[]` | `[{ key ("ip:<addr>"\|"login:<addr>"), reason, until }]` |
| `pool_events` | see `events-v1.md` | |
| `pool_subscribe` / `pool_unsubscribe` | WebSocket only, see `events-v1.md` | subscription id / bool |

`admin` additions:

| Method | Params | Result |
|---|---|---|
| `admin_stratumBan` | `[key, durationSeconds, reason?]` | `true` |
| `admin_stratumUnban` | `[key]` | `true` |

Errors:

- `-32050 gap` and `-32051 lagging` (events).
- `-32052 stratum disabled`: any `pool_*` call while stratum is off returns this, except `pool_status`, which reports
  `enabled: false`.
