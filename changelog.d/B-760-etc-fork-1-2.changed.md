- **ETC's forks after Spiral are now ETC Fork 1 and ETC Fork 2 (B-760; user decision 2026-12-08 on ECIPs discussion
  #593).** Scheduled on no shipped chain (ETC, Mordor and Gorgoroth set no key), so every shipped chain's blocks, state
  roots and fork id are unchanged.
  - **ETC Fork 1** (`etc-fork-1-block-number` or `etc-fork-1-timestamp`): the EVM set spec 032 called Bastion
    (EIP-1153, 5656, 6780, 2537 at 0x0b-0x11, 7823, 7883, 7939, 7951), the zero-base-fee fee market it called Olympia
    Zero (EIP-1559 with the base fee pinned to 0, EIP-3198) and EIP-7702. Transaction types 0, 1, 2 and 4 are valid
    from Fork 1. Type 3 is invalid at every ETC block, now also where an ETC chain conf declares a Cancun timestamp
    (block validation and the pool's type gate both refuse it on `network-type = etc`). EIP-7702 reuses the ETH implementation, gated on Fork 1's block or timestamp
    rather than ETH's Prague timestamp.
  - **ETC Fork 2** (`etc-fork-2-block-number` or `etc-fork-2-timestamp`): EIP-7623 (the calldata floor) and EIP-7825
    (the 2^24 per-transaction gas cap). It requires Fork 1, at or after it, and is active in a block only where Fork 1
    is. EIP-8141's ETC profile (type 6) is not implemented yet, so type 6 stays invalid on ETC.
  - **Config.** The keys `bastion-*`, `olympia-zero-*` and `frames-*` are retired: a chain conf that sets any of them
    (any value, `null` included, on either network type) refuses to start, and the error names the key that replaces
    it. The refusal of `olympia-block-number` and `london-block-number` on ETC now names `etc-fork-1-*`.
  - **`eth_config`, logs, TUI and `admin_nodeInfo`** name the forks "ETC Fork 1" and "ETC Fork 2". `eth_config` lists
    a row for Fork 2 too (Frames had none).
  - **`scripts/etc-private-net`.** `--bastion-block` and `--olympia-zero-block` are refused; use `--etc-fork-1-block`
    (and optionally `--etc-fork-2-block`). An existing net directory must be re-initialised with `init.sh --force`.
