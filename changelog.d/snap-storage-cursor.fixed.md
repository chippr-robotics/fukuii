- **SNAP storage download: a pivot move no longer strands large contracts.** The place a contract's download goes on
  from after a pivot move now counts the ranges still in the queue. Without them its lowest range could be answered but
  never used, and the storage phase was force-completed with the rest left to node-by-node healing. An account whose
  only work left is a chunk waiting for a range nobody will send is moved on, and a contract with a range skipped after
  five empty replies goes to healing whole. New `[STORAGE-ORDER]` log lines count each case.
