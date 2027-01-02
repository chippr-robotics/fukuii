- **A reorganisation takes blob transactions back into the pool with their blobs (B-1281).** The sidecars of included
  blob transactions are kept until their block is final, within the new setting
  `fukuii.txPool.included-blobs-budget` (default 128 MiB, on top of `blob-sidecar-budget`), and `engine_getBlobs` finds
  their blobs meanwhile. A blob transaction whose sidecar is no longer held stays out of the pool.
