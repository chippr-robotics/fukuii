- **History cutoff `pivot`, and `spiral` on ETC and Mordor (B-552, spec 018 C9a PR4).** `fukuii.history.chain =
  "pivot"` now works on a fresh datadir: the SNAP hand-off at pivot P records the cutoff P + 1, anchored on P's hash
  (P + 1 is not stored at the hand-off, and a proof-of-work reorg may replace it), in the same synced write that marks
  SNAP done, with the backfill cursors at P; a checkpoint import at C records C + 1 anchored on C the same way. The
  header download from genesis still runs, so the pivot's total difficulty stays exact; no body or receipt below the
  cutoff is fetched, except the five ommer-window bodies below the pivot, which are kept. After an escalation, a
  re-SNAP to P2 keeps the cutoff when every block from it to P2 is held on P2's chain (judged by parent hashes), with
  its anchor moved onto that chain; otherwise the cutoff rises to P2 + 1, written before the hand-off and acknowledged
  by the chain downloader that is alive (never written over a live one; a long walk runs off the SNAP actor's thread).
  The cutoff is never lowered. A heavier branch that forks below the anchor is followed: the anchor is this node's own
  record, not a configured point, so the header download no longer refuses it. `pivot` is refused only where a sync
  from genesis is certain (SNAP off and no checkpoint import) or on a datadir synced without a recorded pivot, or
  whose anchor block the chain it follows has left (refused as that); a node that falls back to a sync from genesis
  records nothing and runs as `none`, with one WARN. On a proof-of-stake chain `pivot` logs one WARN about the
  consensus client's block-serving window while its cutoff is inside it, naming Lighthouse's `--prune-payloads=false`,
  Prysm's `--save-full-execution-payloads` and the chain's named points. `spiral` resolves on ETC mainnet (19,250,000)
  and Mordor (9,957,000) to the hashes forge signed (T329); the number is read from `spiral-block-number`. `none`
  stays the default and writes nothing. The EG-12 run harness now runs every node with `fukuii.history.chain = none`
  and refuses any other value.
