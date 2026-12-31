- **A full blob pool keeps the blob transactions most likely to be included (B-1281).** At `blob-sidecar-budget`, a blob
  transaction is taken only in the place of ones that rank lower: those the chain cannot include yet for their nonce or
  balance first, then by how far their fee caps are from payable, then by tip. No sender is left with a nonce gap. A
  local submission that finds no room is refused with an error. Blob transactions have their own lifetime,
  `fukuii.txPool.blob-transaction-timeout` (default 3 hours), no longer count against `tx-pool-size`, and are held to
  `fukuii.txPool.max-blob-txs-per-sender` (default 16). At a new head, those whose nonce the chain has used leave the
  pool, as do those their sender's balance no longer covers.
