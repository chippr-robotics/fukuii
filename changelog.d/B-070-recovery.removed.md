- **The storage half of the post-SNAP recovery is gone, with its metric `recovery.storage.downloaded` (B-070).** It
  downloaded missing storage tries into the hash-keyed store, and refused to run on the unified state layout, the only
  one a node has. The recovery scan, the background audit and the checkpoint import now read and write the state by
  position only.
