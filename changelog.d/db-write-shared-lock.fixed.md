- **A slow database write no longer holds up every reader of the database.** Each write held the database lock alone until
  RocksDB had taken it, so when the disk fell behind, sync, JSON-RPC, the Engine API and metrics all waited for that one
  write (up to 81 seconds in a Hoodi SNAP sync). Reads and other writes now go on beside it. While a block's state is being
  written, a request for a new view of the state still waits for that write.
