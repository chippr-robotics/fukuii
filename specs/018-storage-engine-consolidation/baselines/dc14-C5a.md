# DC-14 figures, C5a: hand-off without a copy, the layout guard and the ancestor window (T209, EG-8)

Recorded 2026-11-30 by dev-node (B-064) from **EG-4**, the fresh Sepolia sync with 24 h of head following under a real
consensus client (T256), run on GCP. Per the user (2026-11-25) these are a **first cloud baseline**, not a delta
against the pinned jar: no same-machine pinned-jar run exists. The import-latency cells are **unmeasured** (B-601):
the Engine API import path logs no `[IMPORT-TIMING]` or `[IMPORT-COMMIT]` line, even with
`state-read-caches.import-timing-log = true`.

## The run

| | |
| --- | --- |
| Jar | fukuii 0.12.184 (path-live on, SNAP on) |
| Host | GCP `n2-standard-8` (8 vCPU, 32 GB), 1,400 GB `pd-balanced` data disk; `-Xmx8g`, `MALLOC_ARENA_MAX=2` |
| Consensus client | Lighthouse v8.3.3 |
| Chain | Sepolia, SNAP from a fresh datadir 2026-11-25 19:34:16Z |
| Sampling | every 5 min: head, peers, datadir bytes, free bytes, RSS (`~/work/sepolia-gate/pull/samples.tsv` on dev-node) |

## Figures

| Figure | Value |
| --- | --- |
| SNAP to hand-off | **5 h 51 min** (19:34:16Z → 01:25:34Z), pivot 12,213,198, 167,006,703 nodes healed |
| Copy at the hand-off | **none**: no `[PATH-PUBLISH]` line (the C5a property) |
| Database at the hand-off | 187 GiB (head state plus the chain so far; 192 G `df` at 01:28Z) |
| Head following, 24 h (11-27 02:48Z → 11-28 02:44Z) | **PASS**: head 12,220,539 → 12,227,315, 4.82 blocks/min, the chain's own rate; lag 5 at the closing check (lag was not sampled every 5 min) |
| Peers during the follow | 20 to 36 |
| RSS during SNAP | p50 5.9 GiB, max 7.8 GiB |
| RSS during the follow | p50 6.1 GiB, max 6.9 GiB (8 GiB heap) |
| Database growth during the follow | 412 → 819 GiB: **full-history backfill, without expiry** (user 2026-11-27; history expiry is C9, B-552) |
| p50 / p99 `[IMPORT-TIMING]` | **unmeasured** (B-601: no line on the Engine API path) |
| `[IMPORT-COMMIT]` | **unmeasured** (B-601) |
| Longest read wait on the state lock | unmeasured (no gauge read during the run) |
| `[STORAGE-PERF]` | not captured |
| Bytes written per block | not separable from the backfill's writes in this run |

## What the figures do and do not say

- The C5a properties held live: the hand-off copied nothing, the layout guard opened the datadir, and the node followed
  the head for 24 h with no `INVALID`, no out-of-memory and no disk-full line (the disk was grown once, 460 → 900 →
  1,400 GB, because the backfill keeps all history; the node was restarted after the grow and resumed).
- Import latency is not here. A later live profile on 0.13.9 (B-049 note, 2026-11-30) found Sepolia catch-up
  **EVM-bound** (about 21 blocks/min, 8 cores busy, disk about 1 % utilised, about 4 GB/s of allocation in
  `ProgramState.copy` and `BigInt` words), so import p50/p99 on the unified layout would measure the interpreter until
  spec 021 lands. Fill these cells once B-601 is fixed, and again after spec 021 S1–S4.
- The background audit's first pass had not finished at the end of the run (255 ks, 1.2 × 10⁹ nodes, 0 holes); that
  belongs to EG-4's own row in the C7 report, not to this file.
