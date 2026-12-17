- **hegota-devnet-0 test script: request transactions get an estimated gas limit (B-930).** `check.py unstake` sent its
  EIP-7002 and EIP-7251 requests with a fixed 400,000 gas, which runs out under the devnet's state-gas pricing (a
  withdrawal request takes about 576,000, a consolidation about 687,000). It now estimates the limit, as the script's
  other transactions do. Test tooling only.
