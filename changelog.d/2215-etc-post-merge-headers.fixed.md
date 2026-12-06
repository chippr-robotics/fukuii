- **ETC no longer accepts post-merge block headers or credits withdrawals (#2215, spec 032 slice 4, B-696).** From
  the Olympia block, an ETC chain accepted the 17-, 20- and 21-field ETH header shapes as well as Olympia's
  16-field one, and executed any withdrawals in the body, minting their amounts. core-geth rejects such blocks, so a
  miner could split the chain. No shipped chain was exposed (Olympia is unscheduled), but private nets with
  `olympia-block-number` set were. ETC now accepts only the 16-field fee-market header once the fee market is
  active (Olympia or Olympia Zero) and only the pre-London header before it; withdrawals are processed only from an
  ETH Shanghai timestamp.
