- **SNAP storage download: no more two-minute stall when every storage trie slot is taken.** When the next range in the
  queue needed a new slot and nothing was in flight, nothing was sent until the stall detection moved the pivot and
  dropped the open tries. The ranges of the contracts that hold the slots are now sent first.
