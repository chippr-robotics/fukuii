- **The node tells peers and RPC clients the history it holds, and no range answer comes back short (B-552, spec 018
  C9a PR1).** Every eth/69+ `Status` and every `BlockRangeUpdate` carried 0 as the earliest block, so a SNAP-synced
  node still backfilling claimed history it did not have. They now carry `min(latest, earliest held block)`: 0 on a
  node that holds every block (a full sync, ETC and Mordor from genesis), the SNAP pivot + 1 until the backfill below
  it ends (also with the chain download disabled), and the checkpoint block + 1 after a checkpoint import. The value is
  read at send time from a range the node keeps current; nothing new is sent when only it changes. A peer's eth/69+
  `Status` whose earliest block is above its latest is refused, as go-ethereum refuses it. `eth_getLogs`,
  `eth_getFilterLogs`, `eth_getFilterChanges`, `trace_filter` and GraphQL `logs` check their range up front and answer
  `-32000 block body not found` for one that reaches blocks not backfilled yet, whatever the filter; a block of the
  range whose header, body or receipts are missing is that error too, where these methods used to stop at the first
  block without receipts, skip a block without a body, or read missing receipts as no logs. A `blockHash` log filter and
  `trace_filter`'s ends are resolved by header. Single-block methods still answer null for a block not held, and
  `eth_feeHistory` its prefix. No new configuration: history expiry itself comes later.
