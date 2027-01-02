- **`trace_block`, `trace_filter`, `trace_replayBlockTransactions` and `debug_traceChain` run a block once (B-1271).**
  They ran the transactions before each one again, so their time grew with the square of a block's transactions.
