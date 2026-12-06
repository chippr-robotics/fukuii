# History Expiry — Keeping Less History

A node that keeps every block body and receipt since genesis needs terabytes on a chain like Sepolia (about 500 to 900 GB of
bodies and receipts on disk, nearly all of it after the merge, and about 100 GB more for the transaction index). History expiry
lets a node keep only a recent part of it, as go-ethereum's `--history.chain` and `--history.transactions` do. It is **off by
default** on every chain, ETC and Mordor included: a node that sets nothing keeps everything and changes no row.

Settings live in `conf/base/history.conf`, under `fukuii.history`:

| Key | Default | Meaning |
|-----|---------|---------|
| `chain` | `"none"` | Which history is kept (below). |
| `transactions` | `0` | The transaction-index window: how many recent blocks keep their transactions in the index. `0` is every held block. |
| `prune.compaction-pause` | `2 seconds` | The wait between two slices of the compaction a prune owes. |

## `fukuii.history.chain`

| Value | Keeps |
|-------|-------|
| `none` (go-ethereum's `all`) | everything: no cutoff, no prune |
| `merge`, `prague`, `osaka` (go-ethereum's `postmerge`, `postprague`, `postosaka`) | from go-ethereum's named block of this chain: ETH mainnet and Sepolia (`merge`, `prague`, `osaka`) and Hoodi (`prague`, `osaka`). A name the chain has no point for refuses the start. |
| `"<number>:<hash>"` | from a custom block of any chain. The hash is required: a number alone is not trusted, since a reorged block has one too. |
| `pivot` | from the SNAP pivot onward (a fukuii extension, the small-device mode). It needs a recorded SNAP hand-off. |

Headers are never expired: the header download from genesis runs and is checked as always. What expires are the **bodies, the
receipts and the transaction-index rows below the cutoff**. The genesis body stays.

### What a node answers for expired history

- JSON-RPC: `4444 pruned history unavailable` for the contents of a block below the cutoff (block, receipts, transaction by
  block and index, uncles, raw methods, `debug_traceBlock*`, `trace_block`), and for `eth_getLogs`, `eth_getFilterLogs`,
  `trace_filter` and GraphQL `logs` whose range starts below it. Headers are answered at every height. A transaction or
  receipt looked up **by hash** answers `null`, as go-ethereum's does once the index entry is gone. `earliest` is the cutoff.
- `eth_capabilities` reports the cutoff as the oldest block of blocks, receipts and logs.
- Peers asking for bodies or receipts below the cutoff are answered as go-ethereum answers: nothing for the range, no gap in the
  reply. The earliest block this node advertises is its cutoff.
- SNAP serving is unaffected: it serves state and reads no history.

### The prune

A datadir that already holds history below a new cutoff is not refused: it starts with one WARN, answers 4444 for the rows below
the cutoff at once, and a background **prune** deletes them.

- It is owned by `SyncController` and runs beside regular sync, on a node that full-synced as well as one that SNAP-synced. It
  does not run while SNAP runs, and stops on an escalation and on a re-SNAP; it begins again from its cursor.
- It deletes only below `min(cutoff, head - 90,000)` (go-ethereum's `FullImmutabilityThreshold`): a cutoff nearer the head is
  answered 4444 at once and pruned as the head moves on.
- It works in bounded batches (at most 64 blocks, 8 MiB and 2,048 index rows each), each one atomic with its cursor, under the
  lock the Engine API and the importer take for the canonical index. A kill at any point resumes from the cursor, and ends where
  an uninterrupted run ends.
- It deletes the bodies, receipts and index rows of the **canonical** blocks, from block 1. An index row is deleted only if it
  names the block being pruned. Side-chain blocks below the cutoff are left.
- The space comes back at compaction, which rewrites about 1 TB on Sepolia. It runs in 256 slices per namespace, one at a time,
  `prune.compaction-pause` apart; the slice reached is recorded, so a stop resumes there. Raise the pause to leave more I/O
  to the node.
- Progress: `app_history_prune_*` and `app_history_compaction_slice` ([Metrics Reference](metrics-reference.md)), and
  `[HISTORY-PRUNE]` log lines.

**A prune is one-way.** History comes back only by syncing again, or on ETH by a later era import. **On ETC there is no era1
archive, so expiry is one-way.** A pruned ETC node is a poor server for ETC nodes that full-sync from genesis, and core-geth peers
cannot tell it is pruned: they ask, and are answered nothing. Do not set a cutoff on a datadir you use as an archive source.

### Proof-of-stake chains: the consensus client

A consensus client must serve `BlocksByRange` for about 146 days (`MIN_EPOCHS_FOR_BLOCK_REQUESTS`). One that rebuilds old
payloads from the execution layer gets `null` from `engine_getPayloadBodiesBy*` for every block below the cutoff. go-ethereum's
named points are all outside that window; `pivot` and a recent custom point are not, so the node logs one WARN at start. Keep
full payloads in the consensus client (for Lighthouse, do not prune payloads) or choose an older cutoff.

## `fukuii.history.transactions`

The transaction index (`l`) is one row per transaction, about 1.16 billion rows on Sepolia. With a window `W`:

- a background pass deletes the index rows of the blocks below `head + 1 - W`, under the prune's lock, and keeps a tail
  (`history.txindex.tail`); a lookup by transaction hash below the window answers `null`;
- the history backfill stores bodies below the window **without** their index rows, so it does not write what the pass would
  delete;
- `eth_capabilities` reports `tx` as a sliding window of `W` blocks and bounds `receipts` by it, as go-ethereum does;
- raising `W`, or setting it back to `0`, indexes the blocks below the tail again, as far as bodies are held.

`W = 0` deletes nothing. go-ethereum's default is 2,350,000 blocks (about 226 million rows, about 20 GB, on Sepolia).

## Recommended settings

| Goal | Setting |
|------|---------|
| Keep everything (archive source, ETC) | `chain = "none"` (the default) |
| ETH mainnet or Sepolia, as go-ethereum's `postmerge` | `chain = "merge"` |
| ETH, pre-Prague history not needed | `chain = "prague"`; `"osaka"` keeps still less |
| A small device, SNAP-synced | `chain = "pivot"` (mind the consensus client above) |
| Less index | `transactions = 2350000` |

The same, as comments, are in each network's `conf/<network>.conf`.
