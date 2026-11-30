- **A backfill no longer blacklists peers that have pruned old history (B-552, spec 018 C9a).** go-ethereum nodes run
  with `--history.chain=postmerge` answer empty for pre-merge bodies and receipts, honestly, and a node backfilling
  from genesis blacklisted each of them for the empty reply. The node now keeps each peer's advertised block range (from
  the eth/69+ Status and every BlockRangeUpdate) and asks an eth/69+ peer only for blocks inside it, each batch clipped
  at the peer's earliest block. An empty reply from an eth/68 peer (which advertises no range), or from a peer whose
  range moved since the request, puts the peer aside for those blocks for ten minutes instead of blacklisting it; only
  a peer that advertised the blocks, still does, and answered empty is blacklisted. A rate-limited WARN says so when no
  connected peer has some of the queued blocks. Regular sync's body fetchers do the same (`BodiesFetcher` passes over a
  peer that answered empty for those hashes; both it and `AncestorBodiesFetcher` ask only a peer that may hold the
  lowest block wanted). A Status with an earliest block above its latest block is refused as a breach of protocol, as
  go-ethereum does.
