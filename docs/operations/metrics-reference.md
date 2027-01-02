# Metrics Reference

This page is the operator-facing reference for every Prometheus metric Fukuii exposes,
what each one means, and where it is visualized. For the narrative monitoring guide
(alert rules, logging) see [SNAP Sync Monitoring](monitoring-snap-sync.md).

## Endpoint and configuration

Metrics are served by an embedded Prometheus HTTP server:

```hocon
fukuii.metrics {
  # Disabled by default — enable it for any monitored deployment.
  enabled = true

  # Default port is 13798; production compose files (Barad-dûr) override this to 9095.
  port = 13798
}
```

Scrape `http://<node>:<port>/metrics` (inside the Barad-dûr containers: `:9095/metrics`).
All application metrics carry the `app_` prefix. Conventions to know when reading the tables:

- **Counters** are monotonic and exported with a `_total` suffix; rate them in PromQL.
- **Timers** (Micrometer) export three series: `<name>_seconds_count`, `<name>_seconds_sum`,
  `<name>_seconds_max`.
- **Gauges** are point-in-time values set by the emitting subsystem.
- JVM and process metrics (`jvm_*`, `process_*`) are auto-registered alongside the app metrics.

**Dashboards referenced below** ("Surfaced in" column):

- **SNAP Sync** — `ops/grafana/Sync/fukuii-snap-sync.json` (rows: Phase & Pivot, Backpressure,
  Progress, Peer Pool Health, Request Health, State Healing)
- **Node Health** — `ops/grafana/ETC Node/fukuii-node-health.json`
- A dash (—) means the metric is exported but not on either of those two dashboards.

Some registered metrics have no emitter wired yet; these are marked **Reserved** and always
read 0. They are listed so operators don't mistake a permanent 0 for a healthy signal.

## SNAP sync phase and pivot

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_snapsync_phase_current_gauge` | gauge | Current SNAP sync phase (see value table below); published by the sync progress monitor on every progress tick. | SNAP Sync: Phase & Pivot; Node Health: SNAP phase |
| `app_snapsync_phase_time_seconds_gauge` | gauge | Seconds spent in the current phase. | SNAP Sync: Phase & Pivot (Time in Phase) |
| `app_snapsync_totaltime_minutes_gauge` | gauge | Minutes since SNAP sync started. | SNAP Sync: Phase & Pivot (Total Sync Time) |
| `app_snapsync_pivot_block_number_gauge` | gauge | Pivot block number selected by the SNAP sync controller. | SNAP Sync: Phase & Pivot (Pivot Block) |
| `app_snapsync_pivot_refreshed_total` | counter | In-place pivot refreshes since sync start (controller rolls the download root when peers stop serving the old one). | SNAP Sync: Phase & Pivot (Pivot Refreshes) |

### `phase_current` values

| Value | Phase | Notes |
|-------|-------|-------|
| 0 | Idle | Not started |
| 1 | AccountRangeSync | Downloading account ranges with Merkle proofs |
| 3 | ByteCodeAndStorageSync | Bytecode + storage download (combined phase; legacy values 2 and 4 are reserved and never emitted) |
| 5 | StateHealing | BFS frontier rebuild + missing-trie-node healing |
| 6 | StateValidation | Verifying state completeness |
| 7 | ChainDownloadCompletion | Downloading remaining chain to the head |
| 8 | Completed | SNAP sync finished |
| 9 | Dormant | Critical-failure backoff: data preserved, waiting (3–20 min exponential) for peers to re-index snapshots |

## Account range download

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_snapsync_accounts_synced_gauge` | gauge | Cumulative accounts written by the account-range phase. | SNAP Sync: Progress (Accounts Progress, Accounts Synced) |
| `app_snapsync_accounts_estimated_total_gauge` | gauge | Estimated total accounts at the pivot; denominator of the progress % panel. | SNAP Sync: Progress |
| `app_snapsync_accounts_throughput_overall_gauge` | gauge | Accounts/s averaged since sync start. | — |
| `app_snapsync_accounts_throughput_recent_gauge` | gauge | Accounts/s over the last 60 s. | SNAP Sync: Progress (Throughput) |
| `app_snapsync_accounts_active_peers_gauge` | gauge | Peers the account coordinator can dispatch to right now (known − stateless − snapless − cooling-down). | SNAP Sync: Peer Pool Health |
| `app_snapsync_accounts_requests_total` | counter | Reserved — account-range request counter; no emitter wired (always 0). | — |
| `app_snapsync_accounts_requests_failed_total` | counter | Reserved — failed account-range requests; no emitter wired (always 0). | SNAP Sync: Request Health |
| `app_snapsync_accounts_download_timer` | timer | Reserved — account-range download latency; no emitter wired (always 0). | SNAP Sync: Request Health (Request Latency) |

## Bytecode download

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_snapsync_bytecodes_downloaded_gauge` | gauge | Cumulative contract bytecodes downloaded. | SNAP Sync: Progress (Bytecodes Progress) |
| `app_snapsync_bytecodes_estimated_total_gauge` | gauge | Estimated total bytecodes; progress % denominator. | SNAP Sync: Progress |
| `app_snapsync_bytecodes_throughput_overall_gauge` | gauge | Bytecodes/s since sync start. | — |
| `app_snapsync_bytecodes_throughput_recent_gauge` | gauge | Bytecodes/s over the last 60 s. | SNAP Sync: Progress (Throughput) |
| `app_snapsync_bytecode_queue_depth_gauge` | gauge | Bytecode coordinator pending-task queue depth. | SNAP Sync: Backpressure |
| `app_snapsync_bytecode_backpressure_gauge` | gauge | 1 while the bytecode coordinator has backpressure engaged, 0 when released. | SNAP Sync: Backpressure |
| `app_snapsync_bytecode_active_peers_gauge` | gauge | Reserved — bytecode-coordinator active peers; no emitter wired (always 0). | — |
| `app_snapsync_bytecodes_requests_total` | counter | Reserved — bytecode request counter; no emitter wired (always 0). | — |
| `app_snapsync_bytecodes_requests_failed_total` | counter | Reserved — failed bytecode requests; no emitter wired (always 0). | SNAP Sync: Request Health |
| `app_snapsync_bytecodes_download_timer` | timer | Reserved — bytecode download latency; no emitter wired (always 0). | SNAP Sync: Request Health (Request Latency) |

## Storage range download

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_snapsync_storage_slots_synced_gauge` | gauge | Cumulative storage slots downloaded. | SNAP Sync: Progress (Storage Slots Progress) |
| `app_snapsync_storage_slots_estimated_total_gauge` | gauge | Estimated total storage slots; progress % denominator. | SNAP Sync: Progress |
| `app_snapsync_storage_throughput_overall_gauge` | gauge | Slots/s since sync start. | — |
| `app_snapsync_storage_throughput_recent_gauge` | gauge | Slots/s over the last 60 s. | SNAP Sync: Progress (Throughput) |
| `app_snapsync_storage_queue_depth_gauge` | gauge | Storage coordinator pending-task queue depth. | SNAP Sync: Backpressure |
| `app_snapsync_storage_backpressure_gauge` | gauge | 1 while the storage coordinator has backpressure engaged, 0 when released. | SNAP Sync: Backpressure |
| `app_snapsync_storage_pending_tries_size_gauge` | gauge | Per-account streaming storage tries held in memory; each is bounded to ~8 MiB, so this × 8 MiB bounds the storage-phase heap footprint. | — |
| `app_snapsync_storage_active_peers_gauge` | gauge | Reserved — storage-coordinator active peers; no emitter wired (always 0). | — |
| `app_snapsync_storage_requests_total` | counter | Reserved — storage request counter; no emitter wired (always 0). | — |
| `app_snapsync_storage_requests_failed_total` | counter | Reserved — failed storage requests; no emitter wired (always 0). | SNAP Sync: Request Health |
| `app_snapsync_storage_download_timer` | timer | Reserved — storage download latency; no emitter wired (always 0). | SNAP Sync: Request Health (Request Latency) |

## State healing

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_snapsync_healing_nodes_healed_gauge` | gauge | Cumulative trie nodes fetched and written by the healing phase, published on every progress tick. | SNAP Sync: Progress, State Healing (Nodes Healed) |
| `app_snapsync_healing_frontier_pending_gauge` | gauge | Healing frontier backlog: missing nodes queued in the healing coordinator and awaiting fetch. | SNAP Sync: State Healing (Frontier Backlog) |
| `app_snapsync_healing_active_requests_gauge` | gauge | In-flight `GetTrieNodes` healing requests held by the healing coordinator. | SNAP Sync: State Healing (Active Heal Requests) |
| `app_snapsync_healing_rebuild_visited_gauge` | gauge | Nodes visited so far by the current frontier-rebuild BFS walk over locally stored state (`[HEAL-BFS]` log lines); updated every 100 k visits and at each BFS level boundary. Resets when a new walk starts; stays flat when healing resumes from a complete persisted frontier. | SNAP Sync: State Healing (BFS Visited, BFS Walk Progress, BFS Progress & Rate) |
| `app_snapsync_healing_throughput_overall_gauge` | gauge | Healed nodes/s since healing started. | SNAP Sync: State Healing (Healing Throughput) |
| `app_snapsync_healing_throughput_recent_gauge` | gauge | Healed nodes/s over the last 60 s. | SNAP Sync: Progress (Throughput), State Healing |
| `app_snapsync_healing_requests_total` | counter | Reserved — healing request counter; no emitter wired (always 0). | SNAP Sync: State Healing (Healing Request Rate) |
| `app_snapsync_healing_requests_failed_total` | counter | Reserved — failed healing requests; no emitter wired (always 0). | SNAP Sync: Request Health, State Healing |
| `app_snapsync_healing_timer` | timer | Reserved — healing batch latency; no emitter wired (always 0). | SNAP Sync: Request Health (Request Latency) |
| `app_snapsync_validation_missing_nodes_gauge` | gauge | Reserved — missing nodes found by state validation; no emitter wired (always 0). | — |
| `app_db_state_handoff_held_excluded_consecutive` | gauge | Hand-offs from SNAP to block import held back in a row because the sync left accounts out. 0 after a hand-off; from 3 on the node logs each at ERROR (`[HANDOFF]`). Alert on `>= 3`. | SNAP Sync: Request Health (Data Integrity) |

> ### Reading the healing walk
>
> After a restart mid-healing, the coordinator rebuilds its frontier with a level-order BFS
> over the locally stored state trie. `healing_rebuild_visited` climbs monotonically during
> **one** walk and is reset to a fresh count whenever a new walk starts — treat it as
> per-walk progress, not a lifetime counter. The dashboard's "BFS Walk Progress" panel
> divides it by a **~119 M node estimate** for ETC mainnet state, so the percentage is a
> rough yardstick, not an exact ETA. While the walk runs, `nodes_healed` and
> `frontier_pending` pulse together: each completed BFS level delivers a batch of
> newly discovered missing nodes (backlog rises), heal requests then drain it
> (`active_requests` shows the in-flight `GetTrieNodes`), and `nodes_healed` steps up.
> If the walk is skipped entirely (`[HEAL-RESTART] Resumed ... from a complete persisted
> snapshot` in the logs), `rebuild_visited` stays flat — that is normal.

## Heal-walk performance observability (spec 002 US2)

These gauges instrument the post-SNAP `[HEAL-BFS]` frontier-rebuild walk so an operator can tell
whether a slow walk is **cache-, GC-, or disk-bound** and whether shared-subtrie re-walk is
inflating the work. They are **observation-only** — they never influence which nodes the walk
enqueues, visits, or declares missing. The coordinator pushes them at each BFS level boundary
(`TrieNodeHealingCoordinator.rebuildFrontierBFS`) and also appends the same numbers to the
`[HEAL-BFS] Level complete` log line.

> **Scope caveat — read this before charting.** The three per-phase timing gauges and the
> inflation ratio are **per-level, last-write-wins**: each level boundary overwrites the previous
> value, so at any scrape they reflect the **most recently completed level**, not a walk total.
> Watch them as a live "what is this level doing" signal, not a cumulative sum. The GC gauges are
> the exception — they are **cumulative since walk start** (the sampler holds a baseline from the
> first level and reports the delta against it), so GC pause/fraction grow over the walk while the
> per-phase/inflation gauges oscillate level to level.

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_snapsync_healing_phase_queue_read_ms_gauge` | gauge | Per-level time (ms) spent in BFS-queue reads (`iterateRange`/`scanRange` chunk fetch). Aggregate CPU across readers when the level runs in parallel sub-ranges. Last-write-wins per level. | SNAP Sync: State Healing (Heal Phase Timing) |
| `app_snapsync_healing_phase_trie_read_ms_gauge` | gauge | Per-level time (ms) spent in `multiGetNodes` — the dominant random trie read. A high value here vs. queue-read/queue-write means the walk is **disk/trie-read bound**; cross-check the RocksDB cache hit-rate below. | SNAP Sync: State Healing (Heal Phase Timing) |
| `app_snapsync_healing_phase_queue_write_ms_gauge` | gauge | Per-level time (ms) spent in `enqueueBatch` (BFS-queue writes). Aggregate CPU when parallel. Last-write-wins per level. | SNAP Sync: State Healing (Heal Phase Timing) |
| `app_snapsync_healing_gc_pause_ms_gauge` | gauge | **Cumulative since walk start.** GC pause time (ms) accumulated in the walk window, sampled via `GcPressureSampler` (JVM-wide GC during the window, which the walk dominates — not attributed solely to the walk). | SNAP Sync: State Healing (Heal GC Pressure) |
| `app_snapsync_healing_gc_fraction_gauge` | gauge | **Cumulative since walk start.** GC pause ms ÷ wall ms over the walk window. A fraction creeping toward, say, 0.2+ means the walk is **GC-bound** — lower the visited cap or raise heap before chasing disk. | SNAP Sync: State Healing (Heal GC Pressure) |
| `app_snapsync_healing_inflation_ratio_gauge` | gauge | Per-level re-walk inflation: `childRefsSeen ÷ max(1, distinctEnqueued)`. **1.0 = no shared-subtrie inflation**; > 1 means child references were seen more than once (the visited-set de-dup gate's workload). **SC-004 guidance: < 1.5× is healthy.** This is the number that justifies any `healing-visited-cap` change — raise the cap only when this ratio is high and you have heap headroom; never set it to a value (e.g. 20M) that risks OOM at 6g. | SNAP Sync: State Healing (Heal Inflation Ratio) |

## RocksDB block cache (spec 002 US2 — `app_db_rocksdb_*`)

These poll gauges sample the RocksDB block-cache hit/miss tickers at scrape time. They are **only
populated when `db.rocksdb.enable-statistics = true`** (statistics add ~1–2 % overhead, so the
flag is off by default); with the flag off, every series reads **0.0**. Use them to confirm a slow
heal walk (high `healing_phase_trie_read_ms`) is genuinely **cache-miss-bound** *before* raising
`db.rocksdb.max-open-files` or `db.rocksdb.block-cache-size` — both of those knobs only help if the
hit-rate is low. The block cache is **off-heap** and counts against the container memory cgroup, so
raise `block-cache-size` cautiously.

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_db_rocksdb_block_cache_hit_total` | counter | Cumulative `BLOCK_CACHE_HIT` ticker since DB open. `0.0` when statistics disabled. | SNAP Sync: State Healing (RocksDB Cache Hit Rate) |
| `app_db_rocksdb_block_cache_miss_total` | counter | Cumulative `BLOCK_CACHE_MISS` ticker since DB open. `0.0` when statistics disabled. | SNAP Sync: State Healing (RocksDB Cache Hit Rate) |
| `app_db_rocksdb_block_cache_hit_rate` | gauge | Derived `hit / (hit + miss)`; `0.0` when statistics disabled or the denominator is 0. A low value during a slow walk = the walk is **cache-miss-bound**; raising `max-open-files`/`block-cache-size` may help. | SNAP Sync: State Healing (RocksDB Cache Hit Rate) |
| `app_db_rocksdb_index_filter_hit_total` | counter | Cumulative index- + filter-block cache hits (`BLOCK_CACHE_INDEX_HIT + BLOCK_CACHE_FILTER_HIT`). `0.0` when statistics disabled. | — |
| `app_db_rocksdb_index_filter_miss_total` | counter | Cumulative index- + filter-block cache misses (`BLOCK_CACHE_INDEX_MISS + BLOCK_CACHE_FILTER_MISS`). A high index/filter miss rate points at too few open files / undersized cache for the SST count. | — |

## SNAP peers, requests, and data integrity

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_snapsync_peers_capable_gauge` | gauge | Handshaked peers that negotiated the SNAP/1 capability, tracked by the SNAP sync controller. | SNAP Sync: Peer Pool Health |
| `app_snapsync_peers_blacklisted_total` | counter | Every blacklist event, regardless of reason group — incremented by the shared blacklist on each add (duplicate of the network counters, kept so the SNAP dashboard can stay within `snapsync_*`). | SNAP Sync: Peer Pool Health (Demotion + Eviction Rate) |
| `app_snapsync_peers_snapless_confirmed_total` | counter | Peers demoted as snapless by the account coordinator after 3 strikes (advertise SNAP but never serve it). | SNAP Sync: Peer Pool Health |
| `app_snapsync_peers_stateless_confirmed_total` | counter | Peers demoted as stateless by the account/storage coordinators after 3 strikes (no longer hold the pivot's state). | SNAP Sync: Peer Pool Health |
| `app_network_lagging_peer_evicted_total` | counter | Peers evicted by the network peer manager's lagging-peer check (best block too far behind). | SNAP Sync: Peer Pool Health |
| `app_snapsync_requests_timeouts_total` | counter | Reserved — SNAP request timeouts; no emitter wired (always 0). | SNAP Sync: Request Health; Node Health: Errors |
| `app_snapsync_requests_retries_total` | counter | Reserved — SNAP request retries; no emitter wired (always 0). | SNAP Sync: Request Health |
| `app_snapsync_proofs_invalid_total` | counter | Reserved — responses failing Merkle-proof verification; no emitter wired (always 0). | SNAP Sync: Request Health (Data Integrity) |
| `app_snapsync_responses_malformed_total` | counter | Reserved — undecodable SNAP responses; no emitter wired (always 0). | SNAP Sync: Request Health (Data Integrity) |
| `app_snapsync_validation_failures_total` | counter | Reserved — state-validation failures; no emitter wired (always 0). | — |
| `app_snapsync_errors_total` | counter | Reserved — general SNAP sync errors; no emitter wired (always 0). | SNAP Sync: Request Health; Node Health: Errors |

## Network (`app_network_*`)

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_network_peers_incoming_handshaked_gauge` | gauge | Currently handshaked inbound peers. | Node Health: Handshaked Peers/Peers; SNAP Sync: Peer Pool |
| `app_network_peers_outgoing_handshaked_gauge` | gauge | Currently handshaked outbound peers. | Node Health: Handshaked Peers/Peers; SNAP Sync: Peer Pool |
| `app_network_peers_pending_gauge` | gauge | Connections in progress (not yet handshaked), from the peer manager's periodic stats. | Node Health: Peers |
| `app_network_tried_peers_gauge` | gauge | Distinct discovered nodes this process has attempted to connect to. | — |
| `app_network_discovery_foundPeers_gauge` | gauge | Nodes currently known to discovery (DHT + DNS). | Node Health: Peers |
| `app_network_discovery_bootnodes` | gauge | Bootstrap and known nodes that discovery enrols with (label `protocol`, as on every row below). | — |
| `app_network_discovery_bootnodes_answered` | gauge | Those of them that answered. 0 a minute after the start means that discovery has nobody to ask. | — |
| `app_network_discovery_nodes` | gauge | Nodes with a valid record. | — |
| `app_network_discovery_nodes_live` | gauge | Those of them that answered recently. | — |
| `app_network_discovery_nodes_eth` | gauge | Those of them whose record names a compatible chain. | — |
| `app_network_discovery_nodes_discovery_only` | gauge | Those of them without a TCP port: used for lookups, never dialled. | — |
| `app_network_discovery_remembered` | gauge | What discovery remembers, by `store`, as of its last lookup. v4: `nodes` (with a record), `bonds` (when each node answered), `bonding` and `record-requests` (under way), `elsewhere` (nodes that answered at another address than the one in their record), `callers` (nodes that contacted this one first). v5: `table` (with replacements), `ours` and `waiting` (nodes of the own chain), `offers` and `offered` (nodes to ask, and asked in the last hour), `unreported`, `connected`, `callers`. | — |
| `app_network_discovery_oldest_bond_seconds` | gauge | v4 only: how long ago the bonded node answered that answered longest ago, without the nodes that discovery enrols with; 0 if there is none. A bond lasts 12 hours and leaves within one `scan-interval`, so this stays below 12 hours and a few minutes. It goes on growing if discovery stops looking for expired bonds. | — |
| `app_network_discovery_lookups_total` | counter | Lookups finished. | — |
| `app_network_discovery_found_total` | counter | Nodes that lookups turned up and that answered; a node can count again in a later lookup. | — |
| `app_network_discovery_rejected_total` | counter | Node records not used, or not in full, by `reason`: `no-tcp` (kept for lookups only), `no-eth`, `fork-id`, `signature`, `address`, `limit` (too many nodes of its network in the routing table); v4 also `record-limit`, `bond-limit` and `caller-limit` (too many already, of the address or network that the node's packets come from or in all), `bonding-limit` (too many at the same time). A node that comes back counts again. | — |
| `app_network_discovery_challenges_sent_total` | counter | discv5 challenges sent, repeats included. | — |
| `app_network_discovery_handshakes_finished_total` | counter | discv5 handshakes that ended in a session. | — |
| `app_network_discovery_dropped_total` | counter | discv5 packets dropped, by `reason`: over a limit (`challenge-limit`, `handshake-limit`, `request-limit`), `no-challenge`, `record`, `signature`, `undecryptable`, `unexpected-challenge`, `unexpected-answer`, `malformed`. | — |
| `app_network_peers_blacklisted_gauge` | gauge | Current blacklist size (live entries in the blacklist cache). | Node Health: Peers; SNAP Sync: Peer Pool Health |
| `app_network_peers_blacklisted_fastSyncGroup_counter_total` | counter | Blacklist events for bad chain-download responses (headers, bodies, receipts), from the SNAP chain downloader and the branch resolver. The name is left over from fast sync, which was removed. | — |
| `app_network_peers_blacklisted_regularSyncGroup_counter_total` | counter | Blacklist events attributed to regular-sync reasons. | Node Health: Errors |
| `app_network_peers_blacklisted_p2pGroup_counter_total` | counter | Blacklist events attributed to P2P/subprotocol reasons (the dominant group in practice). | — |
| `app_network_messages_sent_counter_total` | counter | Wire-protocol messages sent across all peers. | Node Health: Network message rate |
| `app_network_messages_received_counter_total` | counter | Wire-protocol messages received across all peers. | Node Health: Network message rate |
| `app_network_peer_info` | gauge (const 1) | One labelled series per handshaked peer — labels `peer`, `remote_address`, `client`, `client_name`, `capability` (e.g. `eth/68`), `network_id`, `direction`, `snap`. Series is removed on disconnect, so cardinality is bounded by live peer count; aggregate with `count by (client_name)(...)`. | Network Nodes dashboard (`ops/grafana/Network/fukuii-network-nodes.json`) |
| `app_network_peer_best_block` | gauge | Peer's advertised head block at handshake (labels: `peer`); refreshed by the periodic best-block re-probe. | — |
| `app_network_lagging_peer_evicted_total` | counter | (Listed under SNAP peers above — emitted by the network peer manager.) | SNAP Sync: Peer Pool Health |

## Blob transactions (`app_blobpool_*`, `app_engine_getblobs_*`)

`app_blobpool_*` is exported on chains with blob transactions only, from the start of the node. ETC and Mordor have none.

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_blobpool_bytes` | gauge | Bytes of blob transactions, by `held`: `pooled`, against `txPool.blob-sidecar-budget`, and `included` (in a block that is not final yet), against `txPool.included-blobs-budget`. A transaction held in part counts as a whole one, as it does against the budget. | — |
| `app_blobpool_transactions` | gauge | How many blob transactions those are, by `held`. | — |
| `app_blobpool_evicted_total` | counter | Blob transactions pushed out of the pool to make room for others. | — |
| `app_blobpool_evicted_bytes_total` | counter | Their bytes. | — |
| `app_blobpool_received_bytes_total` | counter | Bytes of blob data in the `PooledTransactions` and `Cells` messages of peers, of use or not, by `form`: `whole` (transactions with their blobs), `body` (transactions without them, from eth/72 peers), `cells` (for transactions to be held whole) and `sample` (for transactions to be held in part). | — |
| `app_blobpool_taken_total` | counter | Blob transactions from peers that were pooled, by `holding`: `full` or `sampled` (in part). One that leaves the pool and comes again counts again. One brought back after a restart or a reorganisation does not. | — |
| `app_blobpool_completed_total` | counter | Blob transactions held in part that were made whole with what peers sent. | — |
| `app_blobpool_peers_dropped_total` | counter | Peers the pool had disconnected over blob data, by `over` (`cells`, `sidecar`) and `client`: `geth`, `nethermind`, `besu`, `erigon`, `reth`, `ethrex`, `core-geth`, `fukuii` or `other`. The log line at INFO has the client's version. Not counted: a message that could not be decoded, a blob transaction sent unasked in `Transactions`, and the flood control's disconnections. | — |
| `app_engine_getblobs_total` | counter | `engine_getBlobs` calls, by `version` and `outcome` (`complete`, `partial`, `missing`, `syncing`). Appears with the first call. | — |
| `app_engine_getblobs_duration_seconds` | histogram | How long an `engine_getBlobs` answer that is a list took, by `version` and `outcome` (`complete`, `partial`, `missing`, as above): from the request being read to the answer being rendered. The time to send it is not in it, nor are `null` answers, errors, empty requests, notifications and batched calls. Appears with the first such answer. | — |

Blob bytes received per blob transaction taken:
`sum(increase(app_blobpool_received_bytes_total[1d])) / sum(increase(app_blobpool_taken_total[1d]))`.

## JSON-RPC (`app_json_rpc_*`)

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_json_rpc_methods_success_counter_total` | counter | RPC calls that returned a successful response. | Troubleshooting dashboard |
| `app_json_rpc_methods_error_counter_total` | counter | RPC calls that returned a JSON-RPC error object. | Troubleshooting dashboard |
| `app_json_rpc_methods_exception_counter_total` | counter | RPC calls that threw an unhandled exception in the controller. | Troubleshooting dashboard |
| `app_json_rpc_notfound_calls_counter_total` | counter | Calls to methods that don't exist (method-not-found). | — |
| `app_json_rpc_healthcheck_error_counter_total` | counter | Failed internal healthcheck evaluations. | — |
| `app_json_rpc_methods_timer_seconds` | timer | Per-method RPC latency, labelled `method=` (e.g. `eth_blockNumber`); one `_count`/`_sum`/`_max` triple per method. | Troubleshooting dashboard |

(The "Troubleshooting dashboard" is `ops/grafana/ETC Node/fukuii-node-troubleshooting-dashboard.json`.)

## Fleet health (`app_fleet_*`)

Served by every role, from the same snapshot as the [admin API](../api/admin-api.md)'s `GET /health`. Each series
carries the tags `role` (`ingest`, `replica`, `archive`, `sim`) and `chain` (the chain key). The snapshot is refreshed
by every `GET /health` and `GET /ready` and every 5 seconds. They register when the admin listener starts, so a node
with `fukuii.admin.enabled = false` serves none.

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_fleet_head_number` | gauge | The best stored block number; `-1` when there is none. | — |
| `app_fleet_finalized_number` | gauge | The finalized block number: the fork choice's on the ETH family (`-1` until one is named), `0` on the ETC family. | — |
| `app_fleet_source_lag` | gauge | Blocks behind the source (`sourceLag`); `-1` when unknown. | — |
| `app_fleet_ready` | gauge | `1` when the node is ready (the `ready` field), else `0`. `GET /health` gives the reasons in `notReady`. | — |
| `app_fleet_fenced` | gauge | `1` in the fenced lifecycle state, else `0`. | — |
| `app_fleet_lifecycle_state` | gauge | `0` running, `1` draining, `2` fenced, `3` stopping. | — |

## Logging, JVM, and process

| Metric | Type | Meaning | Surfaced in |
|--------|------|---------|-------------|
| `app_logback_events_total` | counter | Log events by `level=` (`error`/`warn`/`info`/`debug`/`trace`), bound from Logback at metrics startup. Rate the `error` series for a cheap fault signal. | — |
| `jvm_memory_used_bytes`, `jvm_memory_committed_bytes`, `jvm_memory_max_bytes` | gauge | JVM memory by `area=` (heap/nonheap) and pool, from the bundled JVM instrumentation. | Node Health: JVM heap¹ |
| `jvm_gc_collection_seconds` | summary | GC pause time and count per collector; `rate(..._sum[1m])` ≈ fraction of wall time in GC. | Node Health: GC time |
| `jvm_threads_current`, `jvm_threads_deadlocked` | gauge | Live and deadlocked JVM thread counts. | Node Health: JVM threads |
| `process_cpu_seconds_total`, `process_resident_memory_bytes`, `process_open_fds`, ... | counter/gauge | Standard process exporter metrics. | — |

¹ The Node Health JVM-heap panel queries the older `jvm_memory_bytes_used` names; the
current exporter emits `jvm_memory_used_bytes` — update the panel if heap shows "No data".

## Families that register once their subsystem starts

The gauges above are what a node mid-SNAP-sync serves. The following `app_*` families are
defined in code but only appear on `/metrics` after their emitting subsystem first runs:

| Family | Emitting subsystem | Examples | Surfaced in |
|--------|--------------------|----------|-------------|
| `app_regularsync_*` | Regular (full) sync block import | `block_current_number_gauge`, `block_bestKnown_number_gauge`, `blocks_imported_total`, `reorg_total`, `reorg_last_depth_gauge`, `blocks_propagation_timer{blocktype=}`; while a proof-of-work branch of more than 512 blocks is followed: `deepbranch_headers_gauge`, `deepbranch_bytes_gauge`, `deepbranch_blocks_missing_gauge`, `deepbranch_fetches_total{ended=}` (`Picked`, `OverTheCap`, `Stalled`, `Dropped`), `deepbranch_headerfetches_total{ended=}` (`Enough`, `NoMore`, `AtTheMost`, `OffTrack`, `TooSlow`, `Failed`, `NotTheBranch`, `Invalid`, `NotJudgedAgain`, `NotChecked`), and `deepbranch_undecided_total`, to alert on: a branch goes on past what this node weighs, and nothing was decided | Node Health: Current Block, Blocks Behind, Block height, Import rate |
| `app_sync_block_*` | Per-imported-block stats | `number`, `gasUsed`/`gasLimit`, `transactions`, `uncles`, `difficulty`, `timeBetweenParent_seconds` | Node Health: Block time, Transactions/Gas per block |
| `app_chain_mess_*` | ECBP-1100 (MESS) reorg arbitration | `rejected_total`, `accepted_total`, `gravity_gauge` | — |
| `app_mining_*` | Internal Ethash miner | `minedblocks_evaluation_timer` | — |
| `app_history_*` | History expiry: the prune, its compaction and the transaction-index window ([History Expiry](history-expiry.md)) | `prune_blocks_total`, `prune_bytes_total`, `prune_txrows_total`, `prune_cursor` (next block visited), `compaction_slice` (0 to 767), `txindex_unindexed_total`, `txindex_reindexed_total`, `txindex_tail` | — |
