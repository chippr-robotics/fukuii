- **Pooled blob transactions survive a restart (B-1281).** They are written to `<datadir>/blobpool`, a file each, and
  pooled again once the node follows the chain, judged at the head first and with their age and origin. The pool still
  serves from memory. The files follow `blob-sidecar-budget`, up to 2 GiB, and a disk that is nearly full or fails only
  costs the restart. `fukuii.txPool.persist-blobs = false` turns it off. No directory is made on a chain without blob
  transactions.
