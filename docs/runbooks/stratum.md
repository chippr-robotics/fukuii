# Stratum Runbook

**Audience**: node operators who let miners connect to a fukuii node directly (solo mining, an ASIC farm, a NiceHash order).

**Scope**: Ethereum Classic and Mordor (PoW) only. Enabling stratum on any other chain, or with a non-PoW protocol,
refuses the start. It is off by default.

The design is in [OPS-006](../adr/operations/OPS-006-stratum-in-node-rewards-out.md) and the spec in
`specs/031-mining-pool-service/`. The node serves miners and records what they do; it pays nobody. Paying miners is the
separate rewards service. The configuration reference is the commented `fukuii.mining.stratum` block in
`src/main/resources/conf/base/mining.conf`; every key below is from it. For the node's own miner and `eth_getWork` see
[Mining Operations](mining-operations.md), and for TLS profiles see [TLS Operations](tls-operations.md).

Addresses in this page are examples: `192.0.2.x` for hosts and `0x...c0ffe` for miner addresses.

## What it does

- One listener port serves two dialects. The first message of a connection picks the dialect.
  - `ethproxy`: `eth_submitLogin`, `eth_getWork`, `eth_submitWork`, `eth_submitHashrate`. This is what most ASIC
    firmware speaks.
  - `es1`: EthereumStratum/1.0.0, NiceHash's `mining.subscribe`, `mining.authorize`, `mining.notify`, `mining.submit`.
- A session's login address is the coinbase of the blocks it finds. Every session is solo: the block pays the address
  the miner logged in with.
- Every share is verified (the hashimoto recomputed) before it is credited. A block is handed to import only after
  that, and only one block per parent.
- A new head reaches every authorized session as a clean job, aiming at under 1 s at the 99th percentile.

## Enable it

1. Pick the listener. The default is loopback only: `127.0.0.1:8008`, both dialects, no TLS.
2. Set the block in your node config (a `.conf` that includes the base config):

```hocon
fukuii.mining.stratum {
  enabled = true
  listeners = [
    { interface = "127.0.0.1", port = 8008, dialects = ["ethproxy", "es1"],
      tls { enabled = false, profile = "default", client-auth = "none" } }
  ]
}
```

3. Restart the node. The start fails with a message naming the key if a bound is wrong, a port clashes with another
   listener, or the chain is not ETC or Mordor.
4. Check that it is up:
   - the start-up log names each listener;
   - `pool_status` (needs the `pool` namespace in the `apis` list of the transport you call it on, see below) reports
     `enabled: true` and the listeners;
   - `app_stratum_listener_up{listener="127.0.0.1:8008"}` is 1 on `/metrics`.

The `pool` namespace (`pool_status`, `pool_workers`, `pool_foundBlocks`, `pool_bans`, `pool_events`, `pool_subscribe`)
is opt-in on every transport: add it to `fukuii.network.rpc.http.apis` (or `ws`, `ipc`) and expose it only to hosts you
trust. The operator methods (`admin_stratumBan`, `admin_stratumUnban`, `admin_stratumKick`, `admin_stratumDrain`,
`admin_stratumResume`) are in the `admin` namespace, which is not in the default `apis` either: add `admin` too, on a
loopback or IPC transport only, or those calls answer "method not found".

Share events are off by default (`fukuii.mining.stratum.events.shares = false`): the node records only `block.*`
events, which keep the Mining view's found blocks, the orphan alert and `pool_foundBlocks` working. A pool that credits
shares from `pool_events` or `pool_subscribe` sets `events.shares = true` before its miners connect; shares made
before that are not in the store. A live `pool_subscribe` reader slower than the pool is held at most
`events.subscription-buffer` events (default 4096, 16 to 1000000); past that its stream ends with `-32051 lagging`,
and it resumes with `pool_events` from the `nextSeq` it was given. Raise it for a consumer with bursty pauses.

On a node whose role is not `ingest` (spec 023: `replica`, `archive`, `sim`), every `pool_*` and `admin_stratum*`
call answers `-32020` (not served by role), whatever `apis` lists.

`pool_foundBlocks` answers `-32052` (`events-disabled`, `starting` or `stopping`) where the node follows no found
blocks; it answered `[]` before B-833. A dashboard that reads it should call `pool_status` first and read
`outbox.state`. `pool_bans` pages its list (`limit` 100 by default); a page can skip or repeat a ban that ends while
the pages are read.

## TLS or plaintext on a public interface

Most ASIC firmware cannot speak TLS. The node therefore treats a non-loopback bind this way:

| Listener | Result |
|---|---|
| Loopback, plaintext | Starts. |
| Non-loopback, `tls.enabled = true` | Starts, with the certificate of the named profile (`fukuii.tls.profiles.<name>`). |
| Non-loopback, plaintext | Refuses the start, unless `allow-plaintext-public = true`. |
| Non-loopback, plaintext, `allow-plaintext-public = true` | Starts, and every start logs a warning naming the listener. |

Guidance:

- Use TLS for anything that crosses the internet, and for miners that support it. `client-auth` is `none`, `want` or
  `need`; a farm can use `need` with client certificates.
- Use a plaintext public listener only on a LAN you control, or for firmware that cannot do TLS, and put the plaintext
  listener on its own port with its own `min-share-difficulty` (below), so a TLS port is not weakened.
- Each listener takes `backlog` (default 1024, 1 to 65535): the accept queue of its socket, which a farm that
  reconnects all at once after a restart fills. The kernel caps it at `net.core.somaxconn`, so a value above that takes
  effect only where `somaxconn` is raised too (`sysctl net.core.somaxconn`).
- A failed TLS handshake is counted as `app_stratum_connections_total{outcome="refused_tls"}`.
- Plaintext stratum carries the login address and the work in the clear. It carries no keys: the node holds none for
  this.

## Sizing

### Connections

- `max-connections` (default 10000) and `max-connections-per-ip` (default 64): one over is closed as it opens.
- With an `es1` listener each session holds an extranonce, `extranonce-bytes` long (2 or 3): 65536 or 16777216 at once.
  The node refuses to start if `max-connections` exceeds that. A session with no extranonce free gets error 20 and is
  closed. Set `extranonce-bytes = 3` for more than 65536 ES1 sessions.
- `idle-timeout` (default 120s) closes a connection that reads and writes nothing; `first-request-timeout` (10s) closes
  one that does not log in.
- `quiet-resend` (default 15s, `0` turns it off): a session that has submitted shares, and then has submitted none on its
  latest job and been sent no job for this long, is sent its latest job again, once per job, and the node logs `quiet for 15s; its
  job was sent again`. An Etchash ASIC (cgminer firmware, EthProxy) can ignore the job that follows a block it found and
  idle until the next head; on a chain it mines alone that head may not come. Sent again, the same job is taken. An
  occasional line is that; one every few minutes from one miner means the miner keeps dropping its work.
  `app_stratum_quiet_resends_total` counts them across the node.

  If the session is still quiet one more `quiet-resend` after that re-send, it is sent a freshly built job (B-855), and
  the node logs `still quiet after the re-send; a freshly built job was sent`. A miner can ignore a job it has already
  seen, even when it is sent again; on the Mordor soak an iPollo idled for 18 minutes until a new head came. The fresh
  job is for the same head with a later timestamp, so it has a new seal hash. The node starts that head's templates
  again: every coinbase gets a new clean job, and ES1 miners get `clean_jobs` true. A share for an earlier job still
  counts. The node does it at most once per `quiet-resend` across all sessions. If the clock second has not moved past
  the head's timestamp, a build round is running, or the head is too new, the node builds nothing and logs the reason at
  INFO (`fresh jobs on block N not built`); the session asks again one `quiet-resend` later, and so on until the miner
  submits on its latest job, a new head arrives, or the fresh job is sent. Submits on an older job do not count: on the
  soak the ASIC kept submitting the job of the block it had just found, every few seconds, for 16 minutes, while it
  ignored the next head's job.

  **One quiet rig resets every miner.** The fresh job restarts the head's templates through the same path as a new
  head, so every coinbase and every session on the node gets a new clean job, healthy miners included, and they drop the
  work in hand. One quiet rig can flush the work of every other miner at most once per `quiet-resend`; a share already
  in flight for an earlier job still counts. `app_stratum_quiet_fresh_jobs_total` counts the fresh jobs sent; the rebuilt
  jobs also count in `app_stratum_jobs_total{clean="true"}` and in `app_stratum_job_latency_seconds`. `0` turns both
  steps off.

  The later timestamp is a real one, read from the node's clock, but on ETC a later timestamp can mean a slightly lower
  difficulty for that one template. The block is valid either way. Still, a miner that keeps going quiet gets a new
  template, at most once per `quiet-resend`, each a little easier than the last; this is the node's own template, and
  the difficulty steps are the formula's, not a rule bent. Set `quiet-resend = 0` where that matters more than a miner
  that stalls.

### Share difficulty

Share difficulty is in expected hashes per share, the unit of block difficulty. A session starts at
`difficulty.initial-ethproxy` (4000000000) or `difficulty.initial-es1` (8589934592) and vardiff aims at one share per
`target-share-interval` (5s), retargeting after `retarget-shares` shares or `retarget-time`, by at most x2 or x0.5 a
step, within `difficulty.min` and `difficulty.max`.

- **ASICs.** Some firmware will not work a target as easy as a test network's. The ETC mainnet difficulty is far above
  any floor you would set; on Mordor, whose difficulty is about 10M, one ASIC did not hash until
  `min-share-difficulty` was 200000000. A floor above the network difficulty does not hide blocks from the node (a
  block is judged against the network target), but a miner sends only what meets the floor, so the blocks it finds
  below the floor are lost. Use a listener of its own for such miners:
  `{ interface = "192.0.2.10", port = 8009, dialects = ["ethproxy"], min-share-difficulty = 200000000 }`.
- **NiceHash.** NiceHash expects a high start: `initial-es1` is 2 NiceHash units. The password of `mining.authorize`
  may carry `d=<n>`, in NiceHash units (for example `d=0.5`), which sets the initial difficulty within
  `[difficulty.min, difficulty.max]` and never below the listener's `min-share-difficulty`.
- **The unit.** `mining.set_difficulty` carries `D = diff1Target / shareTarget`, where `diff1Target` is `0x00000000ffff`
  followed by 52 zero hex digits. One NiceHash unit is therefore about 4.295e9 expected hashes (2^32), so `initial-es1`
  is about 2.0. This is the base the share difficulty is measured against; it is not the node's block difficulty unit
  until you multiply by 2^32.

### Verification

Verification runs on its own threads, apart from import and sync.

- `verification.mode = "light"` (default) verifies from the epoch's light cache, which the node already holds: about
  3 ms of one core per share, in the order of 300 shares per second per thread, with no DAG on disk or in memory.
  That is an estimate from a Mordor epoch; read your own load from `app_stratum_verify_seconds` and
  `app_stratum_verify_queue`.
- `mode = "full-dag"` verifies from the epoch's full DAG once it is ready, light until then. About 7 GiB is mapped for
  two DAGs on ETC mainnet, and minutes of one core go to generating each. Use it for a farm that light mode cannot
  keep up with, and give the page cache room. `dag-dir` must not be the miner's `ethash-dir`.
- `verification.threads` (default 2) and `verification.queue` (default 4096). Work submitted while `queue` checks wait
  is answered busy (error 26). A busy answer throttles a session and never strikes its address.
- `verification.deadline` (default 30s, at least 1s and below `idle-timeout`): how long one share's verification may
  take. Past it the session is answered busy (error 26) and reads its next request, the node logs a WARN with the
  session id, and `app_stratum_verification_timeouts_total` counts it; a result that comes later is dropped. A count
  above zero means a verification thread is wedged or a light-cache build is very slow: look at
  `app_stratum_verify_seconds` and a thread dump.
- Raise `threads` before raising `queue`: a deep queue only delays the answer.

### Solo coinbases

Each distinct login on a head needs a block template of its own. `solo.max-coinbases` (default 64) caps the distinct
logins served per head; one more is refused at authorize with error 27. A farm that logs every rig in under its own
address can reach this: see the abuse limit below.

## Abuse settings

The abuse policy is always on while stratum is. It scores each remote IP address across its connections, within
`abuse.window` (10m). The sequence for an address that earns strikes is: the first strike throttles it, the second
closes the connection, the third bans the address for `abuse.ban-duration` (30m). Only IP addresses are banned
automatically, never a login. An IPv6 client is scored by its /64.

| Key | Default | What it limits |
|---|---|---|
| `invalid-ratio` / `stale-ratio` | 0.3 / 0.5 | Invalid and stale shares as a share of an address's submits. Judged every `check-after-shares` (30) submits |
| `malformed-limit` | 5 | Malformed requests before a session is closed |
| `invalid-share-limit` | 10 | Invalid submits in a row that close a session |
| `max-requests-per-second` | 50 | Per session, burst twice that |
| `busy-limit` | 200 | Busy answers that throttle (never strike) |
| `authorize-failure-limit` | 10 | Bad logins (error 24) that strike an address |
| `connection-refusal-limit` | 100 | Refusals at `max-connections-per-ip` that strike an address |
| `max-coinbases-per-ip` | 8 | Distinct logins at once from one address; one more is refused with error 27 |
| `throttle.difficulty-factor` / `throttle.submits-per-minute` | 4 / 60 | What a throttled session gets (a cap per session, not per address) |
| `whitelist` | `[]` | CIDR blocks never banned automatically |
| `max-tracked` | 100000 | Addresses scored and bans held at once |

**NiceHash and farm operators: raise or whitelist `max-coinbases-per-ip`.** A NiceHash order, or a farm that logs
each rig in under its own address, shows the node many distinct logins from few IP addresses. With the default of 8,
the ninth login from one address is refused with error 27 ("At most 8 login addresses at once from one IP address on
this node"), and the miner sees an authorize failure. (The `solo.max-coinbases` cap is also error 27, with the text
"this node serves at most N solo coinbases per block; try again on the next block or another node".) Either raise `abuse.max-coinbases-per-ip` (1 to 4096), or put the source addresses in
`abuse.whitelist`, for example `["192.0.2.0/24"]`, which also stops automatic bans of them. A whitelisted address is
still held to `max-connections-per-ip`, an IPv6 one by its /64, and its shares are still verified. Raising
`max-coinbases-per-ip` does not raise `solo.max-coinbases`: set that too if the distinct logins on one head exceed 64.

Collateral to know about:

- The policy scores an address. Every client behind one NAT, or in one /64, shares the throttle and the ban that one of
  them earns.
- A TCP load balancer in front of the node makes every client one address (no proxy protocol is read). The policy then
  throttles and bans everyone at once, and whitelisting the balancer turns automatic bans off for all of them. Expose
  stratum directly, or whitelist only a LAN you trust. Never whitelist a load balancer.
- A farm hit by a job lag or a reorg is throttled by the ratios, never banned, in one window. A stale submit within 5 s
  of a new head is not counted.

Manual control: `admin_stratumBan` with `[key, durationSeconds, reason?]`, where `key` is `ip:<address>` or
`login:<address>`, and `admin_stratumUnban` with `[key]`. `durationSeconds` is 1 to 2592000 (30 days), decimal or
a `0x` quantity; a bad key or duration answers `-32602`, a full operator ban table `-32053`, and every `admin_stratum*`
call answers `-32052` while stratum is off. Bans last until they end or the node restarts. `pool_bans`
lists them. `admin_stratumKick` closes one session (see Farm failover and drain).

## Things miners and operators trip over

These were found running real ASICs and a NiceHash order against the node.

- **`mining.set_difficulty` is a plain decimal.** The node writes `D` without an exponent, and an integral value keeps
  its decimal point (`2.0`). `D` is rounded up so a miner's target is never easier than the node's: a miner that derives
  its target exactly never finds a share the node rejects as low difficulty. Some miners clamp `D` to a minimum of their
  own; such a miner works to a harder target than the node's, which is safe, and finds fewer shares.
- **EthereumStratum/2.0.0 is refused.** An ES1 `mining.subscribe` that asks for `EthereumStratum/2.0.0` (or any version
  other than 1.0.0) is answered with error 20 and the connection is closed. The node implements EthereumStratum/1.0.0
  only, so set the miner or the NiceHash order to 1.0.0.
- **Worker labels can merge.** A worker name is a label, cut to 32 characters of `[A-Za-z0-9._-]` (other characters
  become `_`), never refused. Per-worker statistics are kept per (login, label), so two rigs that log in under the same
  address with the same worker name, or with names that differ only past the 32nd character or in replaced
  characters, are counted as one worker. `pool_workers` and the per-login metrics sum them. Give each rig a distinct
  name to see it separately. On ES1 the worker named in `mining.submit` is not checked: the session's login is
  credited.
- **Statistics are unauthenticated.** A login is an address anyone may type, so per-worker statistics describe the
  traffic under that login, not its owner.
- **The ES1 nonce.** The miner nonce is `8 - extranonce-bytes` bytes, or the full 8 bytes when they start with the
  session's extranonce. Anything else is counted malformed.
- **An unknown method is error 20 and never counted as malformed**: miners probe for methods on each connect. A session
  that sends 100 of them between shares is closed.

## Managed miners

`fukuii.mining.stratum.managed-miners` (default `[]`) lists cgminer-API miners the node polls every 10 s for the TUI's
Mining view (FR-068): hash rate, shares, temperatures, fans, pools, and whether the active pool is this node. Nothing
is discovered; only the miners listed are contacted, and only while stratum is enabled. ETC only: a list on another
chain refuses the start. At most 64 entries, each `{ name, address, port = 4028, api = "cgminer", write = false }`:

- `name`: 1 to 32 letters, digits, `-` or `_`, unique; the TUI's `miner <name>` command and the metrics' label.
- `address`: an IP literal; a host name is refused (a lookup would block the poll past its deadline).
- `write = true` allows the Ops actions (`addpool`, `switchpool`, `enablepool`, `disablepool`, `removepool`,
  `restart`, `point-here`, `restore`), each confirmed and logged. The miner's API must allow writes from this host.
  `restart` counts as done only on cgminer's own answer (`RESTART`, or `{"STATUS":"RESTART",...}` to the JSON request
  the node sends), a STATUS reply that is not an error, or a dropped connection; any other reply fails.

Metrics: `app_stratum_managed_miner_up{miner}` and `app_stratum_managed_miner_hashrate{miner}` (H/s). Text the miner
sends is truncated and its control characters replaced before it is logged or shown.

## Monitoring

Everything an operator watches comes from the same metrics.

- **`/metrics`** (the `app_` prefix; per-login series are off unless `metrics.per-login = true`). The
  `fukuii-stratum` Grafana dashboard, folder "ETC Mining" (`ops/grafana/ETC Mining/fukuii-stratum.json`), has rows for
  the overview, work, shares, verification, found blocks, abuse, the event outbox and the node's import and head lag,
  with a collapsed per-login row.
- **Terminal dashboard (`--tui`)**: the Mining view, key `0`, on ETC and Mordor only. See
  [Console UI](../architecture/console-ui.md#mining-view-stratum).
- **RPC**: `pool_status`, `pool_workers`, `pool_foundBlocks`, `pool_bans`.

Numbers to watch:

| What | Where | Healthy |
|---|---|---|
| Head to notify p99 | `app_stratum_job_latency_seconds` | under 1 s |
| Stale + invalid share of submits (10 min) | `app_stratum_shares_total` | under 10 % |
| Busy answers | `app_stratum_shares_total{outcome="busy"}` | none |
| Verify queue | `app_stratum_verify_queue` | near 0 |
| Pool hashrate | `rate(app_stratum_share_difficulty_total[5m])` | near your miners' real rate (noisy at low share rates) |
| Event outbox | `app_stratum_events_dropped_total`, `_commit_failures_total`, `_gap_total` | not moving |

Found blocks still being followed are counted by status (pending, canonical, uncle, orphaned) in
`app_stratum_found_block_status`; a block leaves it when it settles. History is in `pool_foundBlocks` and the Mining view.

## Farm failover and drain

Run two nodes, each with its own stratum listener, and list both in the miners' pool settings, the closer one first.
The miners fall to the second when the first stops answering.

For a planned restart of the primary, drain it first so no new miner connects to a node that is about to stop:

1. Confirm the secondary is up, synced and has its listener bound (`app_stratum_listener_up` is 1), and that your
   miners list it.
2. Drain the primary: `admin_stratumDrain` over RPC (the `admin` namespace), or `stratum drain` in the terminal
   dashboard's Ops view. A drained node refuses new connections, counted as
   `app_stratum_connections_total{outcome="refused_drain"}`, and `pool_status` reports `draining: true`. Sessions
   already open stay open and keep working, so drain alone moves no one. Miners that reconnect are refused and fall to
   their next pool.
3. Let the open sessions leave: they end when the miner reconnects elsewhere, or close one with `admin_stratumKick
   [sessionId]` (Ops: `stratum kick <session>`). The RPC takes the full 32-hex-digit session id, which is in each
`session.opened` event (`pool_events`); the Mining view's worker detail shows the first 12 digits, and the TUI command
accepts a prefix of 6 or more. A kicked session's `session.closed` event carries `reason: "abuse"`:
   events v1 has no separate operator reason (it is planned for v2), so a consumer cannot tell a kick from an abuse
   close.
4. Watch the primary's `app_stratum_sessions` fall to 0 and the secondary's rise to the farm's size.
5. Restart or upgrade the primary. Drain is held in memory and does not survive a restart: the node comes back
   accepting connections. If you want it to stay out, drain it again, or keep miners pointed away.
6. Undo with `admin_stratumResume` (Ops: `stratum resume`) if you drained and are not restarting. Then check
   `app_stratum_listener_up` is 1 and the head matches the secondary's, and confirm shares per second are what they
   were.

Builds before spec 031 S8b (before 0.14.16) have no drain or kick: take the node out by removing its listener from the
configuration and restarting, which closes every session at once.

Both nodes find blocks on the same chain, and one block per parent is handed to import on each node; the two nodes
do not coordinate, so a block found on one is a normal import to the other.

## MCP tools

The node's MCP server (`mcp` namespace, [MCP](../MCP.md)) has stratum tools for an agent or a script. Add `mcp` to the
`apis` of a loopback or IPC transport: with stratum on it carries what `pool` carries.

- Reads, answering what `pool_*` answers: `stratum_status` (plus the workers' hashrate estimate and the
  `quiet-resend` counters), `stratum_workers`, `stratum_found_blocks`, `stratum_bans`; and the managed miners as the
  Miners panel shows them: `stratum_miners`, `stratum_miner` (by `name`). With stratum off, on a chain other than ETC,
  on a role other than `ingest`, or with no `managed-miners`, each says so instead of failing.
- Miner writes: `stratum_miner_point_here`, `stratum_miner_restore`, `stratum_miner_restart`,
  `stratum_miner_enable_pool`, `stratum_miner_disable_pool`. They run the same `ManagedMiners` functions as the Ops
  view's `miner` action, so a miner with `write = false`, or one that did not answer its last poll, is refused. They
  are also off unless `fukuii.network.rpc.mcp.miner-writes = true` (default false); off, nothing is sent. A write
  names the pool it expects (`expect_url`, `expect_user`, as `stratum_miner` showed it) and sends nothing where the
  miner's pools say otherwise. Point-here always adds this node's plaintext `ethproxy` listener as `<coinbase>.<name>`:
  it takes no URL or user. Each write is sent once, within a 15 s deadline; a write already running to the same miner
  refuses another. On `outcome unknown`, read `stratum_miner` before anything else. With `miner-writes = true` each
  start logs an INFO line, and a WARN where a non-loopback HTTP or WebSocket endpoint serves `mcp`.
- Prompts: `mcp_stratum_health_check` (read-only) and `mcp_stratum_miner_window` (point a miner here for a window and
  restore it, asking before each write).

There are no MCP tools for ban, unban, kick, drain or resume: use the `admin_stratum*` methods or the Ops view. Keep a
point-here window on shared hardware to an hour or less, and restore it: the record is held in memory, so a node
restart forgets it, and the miner must then be switched back by hand. The Claude skill
`.claude/skills/fukuii-stratum-operations` walks through this.

## Live window procedure

A live window is a bounded period on a real network with real miners (an ASIC, a NiceHash order) to prove the
service. Use a test network (Mordor) first.

Before:

1. Run the node alone on the host: no builds, no other long job next to it. Verify the node is synced to the head.
2. Config: stratum enabled, the listener and its `min-share-difficulty` for the miner you will point at it, the
   `pool` namespace on a loopback transport, `allow-plaintext-public = true` only if the miner needs a non-loopback
   plaintext listener, and the miner's source address in `abuse.whitelist` if a farm or NiceHash order will use many
   logins.
3. Start the node. Check the listener is up, `pool_status` answers, and `/metrics` carries the `app_stratum_` series.
4. Open the Mining view or the `fukuii-stratum` dashboard, and note the baseline: import time, head lag, CPU.

During:

1. Point the miner at the listener, for example `stratum+tcp://192.0.2.10:8008`, with the login
   `0x...c0ffe.rig1` (`0x` plus your own address). For NiceHash use EthereumStratum/1.0.0 and an `es1` listener.
2. Within a minute: the session appears (`app_stratum_sessions`, `pool_workers`), `set_difficulty` precedes the first
   `notify`, accepted shares count, and vardiff settles near one share per `target-share-interval`.
3. Watch stale and invalid share rates, busy answers, job latency, and the import time and head lag beside the share
   rate. They must not move because of the share load.
4. When a share meets the network target, the node submits a block: check `app_stratum_blocks_found_total` and
   `pool_foundBlocks`, then that the block's coinbase is the login address on the chain.
5. Stop on any of: head lag beyond a few blocks for over a minute, a busy rate that does not fall, a bad-share alert
   with a miner that you cannot explain, or an unexplained crash.

After:

1. Stop the miner, then drain or stop the listener. Check the sessions return to 0.
2. Record what you ran: node commit, miner and firmware version, dialect, difficulty settings, hours, shares by
   outcome, blocks found and imported, and any error codes seen.
3. If you changed `max-coinbases-per-ip`, `whitelist` or `allow-plaintext-public` for the window, put them back.
4. Do not leave real addresses, host addresses or the miner's management address in anything you publish.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| Node refuses to start naming stratum | A plaintext non-loopback listener, a port clash, a bound out of range, `max-connections` over the extranonce space, or a chain that is not ETC or Mordor | Read the message; set TLS, `allow-plaintext-public`, or the key it names |
| Miner is told error 27 at login | `max-coinbases-per-ip` or `solo.max-coinbases` reached | Raise or whitelist, see Abuse settings |
| Miner is told error 24 | Bad login address, or a banned login | Check the address; `pool_bans` and `admin_stratumUnban` |
| NiceHash order connects and is closed | It asked for EthereumStratum/2.0.0, or no extranonce is free | Set 1.0.0; raise `extranonce-bytes` |
| ASIC connects but sends no shares | Its minimum difficulty is above the session's | Give it a listener with a higher `min-share-difficulty` |
| Shares answered busy | The verification queue is full | More `verification.threads`, or `full-dag` for a large farm |
| Connections refused | `max-connections`, `max-connections-per-ip`, or a ban | `app_stratum_connections_total{outcome=...}` names which |
| Shares stale after every block | A miner lagging its jobs, or a path with high latency | The first 5 s after a new head are not counted against an address |
