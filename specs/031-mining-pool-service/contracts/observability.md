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
| `stratum_quiet_resends_total` | counter | — | Jobs sent again to a session that shared and then went quiet for `quiet-resend` (B-818). Each is a miner that dropped a job; a steady rate means a firmware that needs it, a burst after a block is the ASIC bug it works around |
| `stratum_quiet_fresh_jobs_total` | counter | — | Freshly built jobs sent to a session still quiet one `quiet-resend` after its job was sent again (B-855): same head, later timestamp, new seal hash. One per quiet episode (until a submit or a new head). The head's rebuild behind it also counts in `stratum_jobs_total{clean="true"}` and adds samples to the job latency histogram |
| `stratum_verification_timeouts_total` | counter | — | Submits answered busy (error 26) because their verification passed `verification.deadline` (B-836). Above zero means a wedged verification thread or a very slow light-cache build |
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
| `stratum_events_writer_up` | gauge | — | **Additive (B-837).** 1 while the event writer runs, 0 once it died on a fatal error or the outbox failed (it stays 0 until the node restarts); NaN before an outbox opened or where `events.enabled = false`. Shares are still credited while it is 0, but the consumer's feed has stopped. Always agrees with `pool_status`' `outbox.healthy`. Suggested alert: `app_stratum_events_writer_up == 0` for 1m. It sees a writer that died, not one that is alive but stuck: watch `stratum_events_dropped_total` for that |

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

As built (S8c, T081a; review fixes after prism and conduit):
- **Client.** `stratum/miners/CgminerClient`: one TCP connection per call, the request JSON with its parameter
  escaped and not followed by a half-close (cgminer reads one request a connection), the reply read to its NUL (or the
  connection's end) within a 5 s deadline for the whole call (2 s to connect) and at most 256 KiB. A reply nested
  deeper than 32 is refused before it is parsed, so a hostile reply cannot overflow the parser's stack. A write is sent
  once. A write whose reply is lost, late or not JSON, or whose connection drops after the request, has an unknown
  outcome: the next call reads `pools`, never the write again. `restart` takes a connection closed or reset after the
  request as done. `STATUS` E or F is a refusal, with its code and message (45: the miner's API does not allow writes
  from this host).
- **Addresses.** A miner's `address` is an IP address written out; a host name is refused at the start, because a
  lookup would block a poll's thread past any deadline.
- **Readings.** Hash rate and hardware errors come from `summary`: `MHS 5m`, or `GHS 5m`, as a number in the key's
  unit or as a string with its own unit (`"138.9773M"`, as the lab ASIC writes it). Temperatures come from `devs`'
  `Temperature`, where it is above 0, and from the `temp*` fields of `stats`. Fans come from the `fan*` fields of
  `stats`. Where none is reported (the lab ASIC reports `Temperature: 0.00` and no `stats` fields), the view says
  "not reported" (`n/r` in the panel), never 0.
- **Active pool.** Of the pools with `Stratum Active` (even a `Dead` one: cgminer keeps the flag of the pool it last
  held), the best by priority, then by number. Without that flag, the first `Alive` pool by priority.
- **Polling.** On ETC with stratum enabled, a `managed-miners` list is polled from the start of the stratum server,
  each miner every 10 s on threads of its own (at most four, daemon, never the TUI's probe thread). A cycle has one
  deadline for all its calls, twice a call's (10 s), and sends `summary` and `pools`, then `devs`, `stats` and
  `version` while it is unknown. A miner whose `summary` or `pools` fails is `down`, and is not written to. Where
  another section fails, what it read last is kept and the detail says which failed. A miner that does not answer keeps what was read last for its detail.
  A failed poll is logged with its exception. With stratum off the list is ignored, with a warning at the start. A
  list on any chain but ETC refuses the start, whether or not stratum is enabled (`ConfigValidator` and the node's
  own start both check it).
- **This node.** A pool is this node where its `host:port` names one of its listeners at:
  - the listener's own address;
  - any address of this host's interfaces, for a listener bound to `0.0.0.0` or `::`; a link-local address matches
    without its `%scope`;
  - the configured public address (`fukuii.network.server-address.advertised-address`), at any listener's port;
  - loopback or `localhost`, only for a miner whose own address is loopback.

  An IPv4-mapped IPv6 address is its IPv4 one. A host name is never looked up, so a pool named by one is never this
  node. The detail never shows a `user:password@` written into a pool's URL.
- **Actions.** All the actions are one `miner` action in the registry, its verb a parameter. Each is a Disrupt with a
  preview and `y`, refused for a miner with `write = false`, one that did not answer its last poll, or one that has
  not answered a poll yet; `ManagedMiners` refuses these too, not only the TUI. A request carries what the operator
  saw when typing it: for `switchpool`, `enablepool`, `disablepool` and `removepool`, the URL and user of the pool
  that number named (`expect-url`, `expect-user`); for `point-here`, the pool it worked for. The preview and the run
  refuse it where the miner's pools say otherwise by then, and the run reads `pools` again, under the miner's lock,
  and sends nothing where that number is no longer that pool, or where `removepool` or `disablepool` would now hit
  the pool it works for. A poll takes the same lock. A pool's password
  (`addpool`) is shown and logged as `***` in the dialog, the Ops view, the audit line and the prompt's history, and is
  in no message; a password shorter than 4 characters (point-here's `x`) is not searched for in the miner's answers.
  A comma or a backslash in `addpool`'s words is refused, because cgminer splits its parameter at commas and reads a
  backslash as an escape.
- **point-here.** Its URL is the first plaintext listener that serves `ethproxy`, at an address the miner reaches: the
  listener's own, or for one bound to all, the public address, else this host's first private IPv4 address. Its user
  is `<coinbase>.<miner name>`, the coinbase an operator chose as the login address (`stratum.md`: the address is
  the coinbase of the blocks the session finds): configured, or set by `miner_setEtherbase`, never the shipped default
  or zero, as `CoinbaseProvider.workEtherbase`. With none chosen, the user must be given.
  `miner <name> point-here [<url>] [<user>]` takes either. The password is `x`. Its run:
  1. reads `pools`, and sends nothing where the active pool is not the one the operator saw;
  2. records the pool active before, by URL and user, and whether it will add ours, in memory;
  3. adds ours unless the miner lists it already (the same scheme, `host:port` and user: a `stratum+ssl` pool at the
     same place is not ours);
  4. reads `pools` again;
  5. switches to ours.

  The record is written before addpool and the switch, so a pool added, or a switch, whose reply is lost (or whose
  next `pools` read fails) is never left without a record: `restore` removes ours where it is listed and copes where
  it is gone. It is refused while
  a record is held, or where the active pool is this node already.
- **restore.** It switches back to the recorded pool, reads `pools` again, and then removes ours, only where
  point-here added it and the miner no longer works for it. A pool the miner listed before point-here stays listed.
  Where the miner still works for ours after the switch, nothing is removed and the record is kept, whether or not
  point-here added it. The record is
  cleared only when it is done, so a restore that stopped half-way (a switch or a remove refused) can be run again.
  Where the recorded pool is no longer listed, it is refused and the record kept. `miner <name> restore forget`
  drops a record that cannot be restored (a Disrupt, logged like the others) and sends the miner nothing, so it is
  allowed for a miner that does not answer. A node
  restart forgets the record, and nothing on the miner is saved.
- **Opening a miner.** The detail opens with `miner <name>`, not with `Enter`. The workers' list keeps `Up`/`Down` and
  `Enter`, and the view has one selection.

### MCP tools (B-896)

The node's MCP server (`mcp` namespace, `docs/MCP.md`) reads the same state as `pool_*` and the Miners panel, and
writes to managed miners through the same `ManagedMiners` functions as the Ops view's `miner` action.

| Tool | Kind | Source |
|---|---|---|
| `stratum_status` | read | `pool_status` (its encoder), plus the workers' summed `hashrateEstimate`, `isServing`, and `app_stratum_quiet_resends_total` / `app_stratum_quiet_fresh_jobs_total` |
| `stratum_workers`, `stratum_found_blocks`, `stratum_bans` | read | `pool_workers`, `pool_foundBlocks`, `pool_bans`: the arguments are the method's options object, checked by its decoder |
| `stratum_miners`, `stratum_miner` | read | `ManagedMiners.status` and `pointed`, as `StratumReader.minerRow` builds the panel's rows; a pool URL without any `user:password@` |
| `stratum_miner_point_here`, `_restore`, `_restart`, `_enable_pool`, `_disable_pool` | write | `ManagedMiners.pointHere`, `restore`, `command(Restart / EnablePool / DisablePool)` |

- **Not enabled.** Where stratum is off, the chain is not ETC, the role does not mine (`RoleProfile.mayMine`: only
  `ingest`), or no `managed-miners` is listed (miner tools), a read answers that in text, not an error; a write is
  refused as an error, and nothing is sent.
- **Writes.** Annotated `readOnlyHint: false`, `destructiveHint: true`. Refused, with nothing sent, unless
  `fukuii.network.rpc.mcp.miner-writes = true` (default false), checked once stratum and the miners are known to be
  on and before any argument's value is read or anything is sent (an argument the tool's schema does not list is
  refused before it, sending nothing too); then `ManagedMiners`
  refuses a miner with `write = false` or one that did not answer its last poll, as it does for the TUI. A write names
  the pool the caller saw (`expect_url`, `expect_user`; point-here: the active pool), matched against the last poll's
  pools in their shown or raw form, and `ManagedMiners` reads `pools` again and sends nothing where it is another pool.
  Point-here takes no URL or user: it adds `StratumEndpoints.pointUrl` as `<coinbase>.<name>`. Each runs on a
  blocking thread (`IO.blocking`) within a 15 s whole-call deadline (lock wait, cgminer calls, the following poll,
  skipped where too little is left), below the 20 s HTTP request timeout; a write that fails past it after a command
  may have been sent answers "outcome unknown: read stratum_miner before any retry". A second write to a miner while
  one runs is refused, nothing sent. Each is sent once and logged at INFO (done) or WARN (refused, unknown) with the
  tool and the registered miner name. A refusal answers `isError: true`. Its answer and log line drop any
  `user:password@` written into a pool URL, as the reads do, and carry no control character (`?`), cut to 512
  characters. A tool refuses an argument its schema does not list, or one of the wrong type.
- **Start-up.** With `miner-writes = true` the node logs an INFO line at each start, and a WARN for each non-loopback
  HTTP or WebSocket endpoint that serves `mcp`.
- **Not in MCP.** Stratum service writes (ban, unban, kick, drain, resume: `admin_stratum*`), and the TUI's
  `addpool`, `switchpool`, `removepool` and `restore forget`.
- **Exposure.** With stratum on, `mcp` carries miner addresses, as `pool` does; `mcp` is in `RpcExposureCheck`'s
  sensitive namespaces, so a non-loopback HTTP or WebSocket endpoint serving it logs a warning at startup.
- **Prompts.** `mcp_stratum_health_check` (reads only) and `mcp_stratum_miner_window` (point-here for an agreed
  window, at most an hour on shared hardware, then restore, confirming each write).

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
