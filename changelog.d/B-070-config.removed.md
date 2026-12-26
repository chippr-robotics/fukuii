- **The settings of the hash-keyed state store are gone (spec 018 C8b, B-070).** A configuration that still sets one
  starts, and the node names the key in one warning: `node-caching`, `inmemory-pruning-node-caching`,
  `db.state-node-reads`, `sync.snap-sync.storage-recovery-max-root-rolls` and `state.path-live = true`.
  - `state-read-caches.decoded-node-cache-bytes` is now `state-read-caches.prefetched-node-bytes`, which is what it
    still sized: the trie nodes the block access list's prefetch may load. A value under the old name
    is still used, with a warning; the new name wins if both are set.
  - The storage screen of the console no longer has a "Reference counts" row: nothing counts references any more.
  - The node writes these warnings after it has truncated its log file, and at the shipped log level: before, neither
    `fukuii.log` nor the console of a default installation showed them. `checkpoint export` gives them too.
