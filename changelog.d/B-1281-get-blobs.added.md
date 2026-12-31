- **`engine_getBlobs` answers from the transaction pool (B-1281).** `engine_getBlobsV1`, `V2` and the new `V3` and `V4`
  return the blobs and proofs of pooled transactions, so a consensus client can take a new block's blobs from its own
  node. `V2` answers all or `null`; `V3` answers `null` in the place of each missing blob; `V4` answers the cells asked
  for of each blob. `V1` answers -38005 once Osaka is active, and the others answer `null` while the node is syncing.
  Counted as `app_engine_getblobs_total{version,outcome}`.
