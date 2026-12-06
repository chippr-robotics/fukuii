- **History prune, compaction and the transaction-index window (B-552, spec 018 C9a PR5).** With a history cutoff set
  (`fukuii.history.chain`, off by default), a background prune now deletes the block bodies, receipts and
  transaction-index rows below it, so a node can keep less. It is owned by the sync controller, runs beside regular sync
  on a node that full-synced as well as one that SNAP-synced, never while SNAP runs, and stops on an escalation and a
  re-SNAP. It deletes only below `min(cutoff, head - 90,000)`, in bounded batches that are atomic with their cursor and
  built under the lock the Engine API and the importer take for the canonical index; an index row is deleted only if it
  names the block being pruned. A kill at any point resumes from the cursor and ends where an uninterrupted run ends.
  The genesis body, headers, the number index, chain weights and block-access lists are never deleted. The space comes
  back through a compaction in 256 slices per namespace (`fukuii.history.prune.compaction-pause` apart), resumed from the
  slice recorded in AppState. `history.earliest` now carries the cutoff's hash once a prune has ended. A new setting,
  `fukuii.history.transactions` (default 0, which deletes nothing), keeps only the last W blocks in the transaction
  index: a lookup by hash below the window answers null, the backfill stores older bodies without index rows, and raising
  W or setting it back to 0 indexes the blocks again. `eth_capabilities` reports the window as go-ethereum does. A gap
  below the cutoff and 90,000 below the head is logged at WARN, not ERROR. Metrics `app_history_*`; operator guide in
  `docs/operations/history-expiry.md`.
