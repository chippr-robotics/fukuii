# Contract: observability — metrics, TUI, Grafana (FR-060..FR-067)

Everything an operator watches comes from one set of metrics:

- the TUI reads the node in-process, like the other views;
- Grafana reads `/metrics`;
- both share the alert thresholds.

## Metrics

Metrics are Micrometer, exported with the `app_` prefix (`metrics/Metrics.scala`). Counters end in `_total`, and
`rate()`/`increase()` are taken of counters only (`GrafanaDashboardMetricNamesSpec`).

### Node (R1), `StratumMetrics`

| Name (without `app_`) | Type | Labels | Meaning |
|---|---|---|---|
| `stratum_listener_up` | gauge | `listener` | 1 while bound |
| `stratum_sessions` | gauge | `dialect` (`ethproxy`\|`es1`), `mode` (`solo`\|`pool`) | Authorized sessions |
| `stratum_connections_total` | counter | `outcome` (`accepted`\|`refused_limit`\|`refused_ban`\|`refused_tls`\|`refused_drain`) | `refused_drain`: refused while the operator holds the service drained (S8) |
| `stratum_jobs_total` | counter | `clean` (`true`\|`false`) | Jobs issued |
| `stratum_job_latency_seconds` | histogram | — | Head import → `notify` sent (SC-003) |
| `stratum_template_build_seconds` | histogram | `kind` (`pool`\|`solo`) | Per (head, coinbase) build (R-03) |
| `stratum_solo_coinbases` | gauge | `bound` (`used`\|`max`) | |
| `stratum_shares_total` | counter | `outcome` (`accepted`\|`stale`\|`duplicate`\|`low_difficulty`\|`invalid`\|`malformed`\|`busy`), `dialect` | |
| `stratum_share_difficulty_total` | counter | — | Σ accepted share difficulty. `rate()` of it is the pool hashrate |
| `stratum_verify_seconds` | histogram | `mode` (`light`\|`full_dag`) | |
| `stratum_verify_queue` | gauge | — | Queue depth |
| `stratum_verify_queue_capacity` | gauge | — | The queue's configured size (`verification-queue`): depth is plotted against it. 0 while stratum is stopped (S8) |
| `stratum_blocks_found_total` | counter | `result` (`submitted`\|`sibling`) | Verified shares meeting the network target: `submitted` to import, or a `sibling` on a parent already handed over (one block per parent, S4) |
| `stratum_found_block_status` | gauge | `status` (`pending`\|`canonical`\|`uncle`\|`orphaned`) | Found blocks still tracked, by status: those not yet settled at `status-final-depth`, read at each scrape without the tracker's lock (S8). A block leaves the gauge when it settles, so it is no total and takes no `rate()`: totals come from `stratum_blocks_found_total` |
| `stratum_bans` | gauge | `kind` (`ip`\|`login`) | |
| `stratum_abuse_actions_total` | counter | `action` (`throttle`\|`disconnect`\|`ban`) | |
| `stratum_events_next_seq` / `stratum_events_oldest_seq` | gauge | — | Outbox head and tail |
| `stratum_events_written_total` | counter | `type` | |
| `stratum_events_commit_seconds` | histogram | — | Group-commit latency (R-11) |
| `stratum_events_subscribers` | gauge | — | Live `pool_subscribe` streams |
| `stratum_events_gap_total` | counter | — | Reads refused with `gap` |
| `stratum_events_dropped_total` | counter | — | Share and session events not appended: the writer's queue was full |
| `stratum_events_commit_failures_total` | counter | — | Commits the store refused; the same events are retried (S7) |

Per-worker series are **off by default** because worker labels explode cardinality. With
`fukuii.mining.stratum.metrics.per-login = true`, `stratum_login_share_difficulty_total{login}` and
`stratum_login_shares_total{login,outcome}` are exported for at most `metrics.max-logins` (default 200) logins. Past
the cap the extra logins are folded into `login="other"`. This is meant for farms. Per-worker detail otherwise lives
in the TUI and `pool_workers`.

### Rewards service (R2)

The rewards service serves its own `/metrics` listener (`rewards.metrics`, spec 030 TLS via a new `ListenerId.RewardsMetrics`)
using the same `Metrics` infrastructure and the `app_` prefix.

| Name | Type | Labels | Meaning |
|---|---|---|---|
| `rewards_events_applied_total` | counter | `node`, `type` | |
| `rewards_consumer_lag` | gauge | `node` | Node `next_seq` − cursor |
| `rewards_consumer_connected` | gauge | `node` | |
| `rewards_pool_blocks` | gauge | `status` (`immature`\|`mature`\|`reversed`) | |
| `rewards_credits_wei` | gauge | `state` (`immature`\|`payable`) | Σ over all miners |
| `rewards_paid_wei_total` | counter | — | |
| `rewards_payments_total` | counter | `outcome` (`confirmed`\|`failed`\|`reconciled`) | |
| `rewards_payments_in_flight` | gauge | — | |
| `rewards_reserve_wei` / `rewards_reserve_floor_wei` | gauge | — | PPS/FPPS reserve vs. floor (FR-036) |
| `rewards_accrual_paused` | gauge | — | 1 while PPS/FPPS refuse to accrue |
| `rewards_round_luck` | gauge | — | Σ round share difficulty ÷ network difficulty, for the last closed round |
| `rewards_signer_up` | gauge | `type` | |

`ExposedMetricNames` gains the rewards registry, so `GrafanaDashboardMetricNamesSpec` checks both dashboards.

## TUI

### Mining view, key `0` (ETC/Mordor only)

On an ETH-family chain, key `0` stays unbound. The view is listed in the sidebar only on ETC. It is a new entry in
`TuiView`, and `docs/architecture/console-ui.md` gets its row. The view has a golden frame at each tier (S, M, L) in
both glyph sets.

| Panel | Contents | Tier |
|---|---|---|
| Listeners | Each listener: address, TLS or plaintext (and the `allow-plaintext-public` warning), dialects, connections/max | S |
| Job | Current job height, age, clean flag; head→notify p50/p99 over 10 min; template build p99 by kind; solo coinbases used/max | S |
| Shares | Last 10 min: accepted/stale/duplicate/low-diff/invalid/malformed/busy per minute as a chart, plus pool hashrate (from Σ difficulty) | S |
| Verification | Mode, threads, queue depth vs. capacity, p99 verify time | M |
| Workers | Top workers by hashrate estimate: login (shortened), worker, sessions, hashrate, accepted/stale/invalid, difficulty, last share age. `Up`/`Down` select, `Enter` opens the worker detail | S (5 rows), M (12), L (all that fit) |
| Found blocks | Newest first: height, hash (short), finder, status, depth. `Enter` opens it in the explorer | M |
| Abuse | Bans by kind with expiry, last abuse actions | M |
| Event outbox | Next/oldest seq, retention used, commit p99, subscribers, gaps refused | L |

**Worker detail** (overlay): the worker's sessions (dialect, remote address, connected for, difficulty), its last
10 min share chart, and its found blocks.

**Overview:** the existing ETC mining panel (`MiningPanel`) gains one stratum row: sessions, pool hashrate, shares/min,
stale %, last found block.

### Alerts and health bar

The thresholds go in `fukuii.tui.alerts`, validated at start like the existing keys. Grafana panels colour at the same
values.

| Alert | Default | Level |
|---|---|---|
| Stratum enabled but a listener is not bound | — | error |
| Head→notify p99 over the last 10 min > `stratum-job-latency-warn` | 1s | warning |
| Stale + invalid > `stratum-bad-share-warn` of shares over 10 min (≥ 100 shares) | 10 % | warning |
| `busy` refusals in the last minute > 0 | — | warning |
| A found block turned `orphaned` | — | warning (10 min) |
| An event subscriber disconnected as `lagging`, or a `gap` read | — | warning |

The ETC Mining health bar includes the stratum checks when stratum is enabled.

### Ops actions

These are in the Ops view, through the existing `ActionRunner`:

| Action | Class | Effect |
|---|---|---|
| `stratum ban <ip\|login> <duration>` / `stratum unban <key>` | Change | Calls the same path as `admin_stratumBan/Unban` |
| `stratum drain` | Disrupt | Stops accepting new connections and lets current sessions finish their jobs. `stratum resume` reverses it. For a planned restart behind a failover pair |
| `stratum kick <session>` | Disrupt | Closes one session |

As built (S8): each runs the function of an admin method, in process: `admin_stratumBan`, `admin_stratumUnban`,
`admin_stratumKick`, `admin_stratumDrain`, `admin_stratumResume` (`pool-rpc.md`). The dashboard has no "Change" class:
a ban and an unban are Disrupt, as every action that closes, refuses or lets back connections is, and each asks for `y`
over its preview. A drained service refuses new connections as `stratum_connections_total{outcome="refused_drain"}`.
The Mining view's alerts read in-process figures, not `/metrics`: the `lagging` count is the node's own counter, not an
exported series (the `gap` reads are `stratum_events_gap_total`). The found blocks' `Enter` (open in the explorer) is
not built: `Enter` on the view opens the selected worker.

### Miner management (FR-068)

Operator-registered miners only, in `fukuii.mining.stratum.managed-miners` (`[{ name, address, port = 4028,
api = "cgminer", write = false }]`), ETC only, off by default. The node talks to each miner's API on a small bounded
client (timeouts, no retries on writes). A miner with `write = false` is read-only.

| Where | What |
|---|---|
| Mining view, Miners panel (M tier and up) | Each registered miner: reachable, API type, hashrate 5 m, accepted/rejected/hardware errors, temperatures and fans, active pool, and whether that pool is this node's stratum |
| Miner detail (overlay) | Its pool list with status, devices, uptime |
| Ops actions (Disrupt, confirm + action log) | `miner <name> addpool <url> <user> <pass>`, `switchpool <n>`, `enablepool`/`disablepool <n>`, `removepool <n>`, `restart`; plus `miner <name> point-here` = addpool this node's stratum + switchpool, and `miner <name> restore` = switch back to the pool that was active before `point-here` and remove ours |

Metrics: `stratum_managed_miner_up{miner}` (gauge) and `stratum_managed_miner_hashrate{miner}` (gauge, H/s); the
label is the operator's miner name, capped by the config list.

## Grafana

Dashboards live under `ops/grafana/ETC Mining/` and are mirrored in `ops/barad-dur/grafana/dashboards/ETC Mining/`
(provisioned folder). Each has an `instance` variable and the same structure as the existing dashboards (description,
`graphTooltip: 1`, Prometheus datasource variable).

### `fukuii-stratum.json`: Stratum operations (node)

| Row | Panels |
|---|---|
| Overview | Listener up; sessions by dialect and mode; pool hashrate (`rate(stratum_share_difficulty_total[5m])`); blocks found (24 h); solo coinbases used/max |
| Work | Head→notify latency p50/p99 (SC-003 line at 1 s); template build time by kind; jobs per minute by clean |
| Shares | Shares/s by outcome (stacked); stale % and invalid %, with the alert thresholds; share difficulty rate by dialect |
| Verification | Queue depth vs. capacity; verify time p99 by mode; `busy` refusals |
| Blocks | Found blocks by status; orphan and uncle rate |
| Abuse | Bans by kind; abuse actions by type; connections refused by reason |
| Event outbox | next − oldest seq; write rate by type; commit p99; subscribers; gap reads |
| Node impact | Import time and head lag (existing node metrics) next to share rate, so SC-005 is visible in operation |
| Per-login (collapsed) | Only populated when `metrics.per-login` is on: hashrate and stale % by login, top 20 |

### `fukuii-pool-rewards.json`: Rewards service (R2)

| Row | Panels |
|---|---|
| Ingest | Consumer connected and lag per node; events applied/s by type |
| Blocks | Pool blocks by status; round luck (last 50 rounds); orphan reversals |
| Money | Immature vs. payable credits; paid per day; payments by outcome; in flight |
| Risk | PPS/FPPS reserve vs. floor; accrual-paused state; signer up |

Both dashboards are covered by `GrafanaDashboardMetricNamesSpec`: every `app_*` name exists, and rates are taken of
counters only.
