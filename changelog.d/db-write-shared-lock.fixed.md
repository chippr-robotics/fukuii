- **A slow database write no longer freezes the rest of the node.** Every write held the database lock alone until RocksDB
  had taken it, so when the disk fell behind, sync, JSON-RPC, the Engine API and metrics all waited for that one write (up
  to 81 seconds in a Hoodi SNAP sync). Reads and other writes now go on beside it; only closing the database waits for all
  of them.
