- **`tx-pool-size` is 6,144 by default, from 1,000, and counts slots of 32 KiB (B-1344),** as go-ethereum's pool does: a
  transaction larger than that counts as several, so the pool takes 192 MiB at most. A value set in a configuration file
  stays as it is. A new peer is told of at most 4,096 transactions, each sender's earliest first. The TUI's Mempool view
  says how many slots are taken.
