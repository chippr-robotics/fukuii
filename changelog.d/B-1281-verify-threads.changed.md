- **Blob proofs are verified beside the transaction pool (B-1281).** The KZG proofs of a peer's blob transaction are
  verified on threads of their own, after its fees, nonce and balance have been checked; the pool answers other requests
  meanwhile. The work waiting is limited, in all and for each peer, and a peer is asked only for the blobs there is room
  to verify. Every proof of a sidecar must be of its own fixed size. Only input the KZG library refuses
  counts against a peer. New setting `fukuii.txPool.blob-verify-threads` (default 2). A chain without blob
  transactions (Ethereum Classic, Mordor) starts no such thread.
