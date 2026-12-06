- **The ETC pool, miner and transaction RPCs judge the next block by its own number and timestamp (#2215, spec 032,
  B-696).** An ETC fork from Bastion on may activate by block number or by timestamp, so every decision taken before
  a block exists now reads both coordinates of that block. The pool's admission rules (transaction type, ECIP-1122
  tip floor, init-code size, EIP-7825 cap) and `eth_sendTransaction` / `eth_signTransaction` /
  `eth_fillTransaction` read the pending block (head number + 1, head timestamp) on ETC: a fork's transactions are
  accepted from the head one block before a block-number fork, and the fee fields are filled with the fork block's
  base fee there instead of failing. ETH keeps go-ethereum's rule, the head's own fork. The miner picks the block
  timestamp before any fork gate and filters transactions against its template header's base fee;
  `prepareTransactions` no longer defaults to block 0 / timestamp 0. The ETC stateless pre-filter uses the config of
  every configured ETC fork, no longer Olympia's while Olympia is unscheduled (identical intrinsic gas on ETC, Mordor
  and Gorgoroth). `eth_simulateV1` narrows a simulated block's timestamp once, before its fork gates. No change on
  any shipped chain: nothing is scheduled at the next ETC or Mordor block.
