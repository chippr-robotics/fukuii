- **The Olympia bundle is retired on ETC (spec 032 slice 6, B-696).** Bastion (the EVM set), Olympia Zero (the fee
  market, with the base fee pinned to 0) and Frames replace it. No shipped chain had scheduled it, so every shipped
  chain's blocks, state roots and fork id are unchanged.
  - **Config.** An ETC chain conf that sets `olympia-block-number` refuses to start, and the error names `bastion-*`
    and `olympia-zero-*`. The exceptions are `"1000000000000000000"`, which loads with a warning, and a missing key.
    - On ETH-family chains the key is still read as London, for one more release, with a deprecation warning.
    - `olympia-gas-target` is no longer read.
    - The key is gone from the etc, mordor and gorgoroth confs and from `enterprise-template.conf`.
  - **Execution.** Olympia's EVM tables and gates are gone. EIP-7702, EIP-7623 and EIP-7825 are off on ETC until
    Frames, and type-4 transactions are refused naming Frames. The EIP-3529 refund arm is ETH London or ETC Mystique.
    ETC's fee market is Olympia Zero only. ECIP-1122's `min-tip` is not read on ETC: the ETC tip floor is 1 wei.
  - **`eth_config` on ETC.** It lists Bastion and Olympia Zero rows keyed on their activation, and no longer the
    Olympia row at 10^18. On ETC mainnet and Mordor, `next` and `last` are now null. Precompiles carry their EIP-7910
    names (`ECREC`, `BN254_ADD`, ...).
  - **Logs and TUI.** The startup milestones no longer list "Olympia:1000000000000000000". The TUI names Bastion,
    Olympia Zero and Frames as not scheduled where it named Olympia.
  - **`scripts/etc-private-net`.** `--olympia-block` is refused. Use `--bastion-block` and `--olympia-zero-block`
    instead; check.sh asserts a 0 base fee and an unmoved treasury.
