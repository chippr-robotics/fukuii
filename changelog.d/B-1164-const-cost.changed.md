- **Constant instruction costs are read from a table (B-1164, spec 039).** The 108 to 110 EVM instructions that only
  touch the stack and always cost the same (arithmetic, comparisons, PUSH, DUP, SWAP, POP, JUMPDEST and the
  environment reads) now take their cost as a 64-bit value from a table built once per fork configuration, instead
  of computing it as an arbitrary-precision number on every step. Costs with a variable part, and every out-of-gas
  outcome, run as before. No consensus rule changes: 6,070 recorded per-step and final-state digests across eleven
  ETC eras and four ETH forks are identical before and after. On hive's `loopMul_d2g0v0_Cancun` (544 Mgas in one
  transaction) a 4-core machine went from about 3.2 s a run (medians 3.2 to 3.4 s) to about 2.6 s (2.6 to 2.7 s);
  a call-heavy transaction is no faster.
