- **Blob-less EIP-8141 frame transactions are gossiped (type 0x06, B-844).** From `bogota-timestamp` (ETH only;
  dormant on every shipped chain) the pool takes a peer's frame transaction through the admission local submission
  applies (static constraints, validation prefix, proof claims, then the sender's account), announces what it holds
  by hash with type byte `0x06` and its size, serves it in `PooledTransactions`, and fetches an announced type-6
  hash. A refusal never drops the peer and is counted under its rule; a refused or evicted frame transaction is
  neither announced, served nor fetched again for five minutes. A blob-carrying frame transaction is still refused
  (spec 033 T007 P4; the per-peer validation debt and the blob wrapper remain).
