- **`get_block` finds the block at a moment (B-1288).** Its new argument `time` takes Unix seconds or an ISO 8601 time
  with a zone, and answers the last block at or before it, how long before, and the next block. A moment outside the
  chain, or among headers the node does not have, is said to be so.
