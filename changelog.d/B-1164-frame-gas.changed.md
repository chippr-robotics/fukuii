- **An EVM frame's gas is a 64-bit integer (B-1164, spec 039).** Gas left in a frame was an arbitrary-precision
  number updated on every instruction; it is now a signed 64-bit field, while every cost is computed as before. No
  consensus rule changes: 6,012 recorded per-step and final-state digests across eleven ETC eras and four ETH forks
  are identical before and after, including calls made with 2^63 − 1 gas and halts that leave gas below zero.
  On hive's `loopMul_d2g0v0_Cancun` (544 Mgas in one transaction) a 4-core machine went from about 4.2 s a run
  (medians 4.2 to 4.4 s) to about 3.2 s (3.2 to 3.3 s); a call-heavy transaction is no faster.
