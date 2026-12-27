- **SNAP storage download: a contract whose storage changed is no longer given up on.** When replies stop matching a
  contract's storage root, the node asks for that one account at the current state root, checks the proof, and goes on
  from where it was with the new root. Before, after three such replies the whole contract was left to node-by-node
  healing. A contract is still left to healing when it is gone or empty, when its root is proven current and the replies
  keep failing, or when it changed five times with no progress in any of its ranges. New `[STORAGE-ROOT]` log lines and the
  counters `snapsync.storage.root.refresh` (by outcome) and `snapsync.storage.giveup` (by reason) show each case.
