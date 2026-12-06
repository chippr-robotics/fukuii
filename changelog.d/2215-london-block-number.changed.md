- **ETH London has its own key, `london-block-number` (#2215, spec 032, B-694).** On network-type = eth chains
  (mainnet, Sepolia, Hoodi, Platåberget, Ephemery, hive) London used to be configured as `olympia-block-number`;
  the shipped confs and hive's `fukuii.sh` (`HIVE_FORK_LONDON`) now use `london-block-number`. A custom ETH chain conf
  that still sets `olympia-block-number` keeps working for one release, read as London with a deprecation warning;
  setting both keys to different blocks, or `london-block-number` on an ETC chain, refuses to start. A file in
  `custom-chains-dir` that fails to load now stops the node, with its path and the reason, when it is the selected
  network's file or shadows a built-in name (it used to be skipped: the built-in conf ran in its place, or the node
  later failed with "not configured"); other broken files are still skipped with an error. EIP-1559 (base
  fee, the header's `baseFeePerGas`, type-2 admission, the miner template and EIP-3529's refund cap) is now decided
  in one place for both chain families. On ETH a block that carries a transaction type before that type's fork is
  now invalid, as in go-ethereum (it was accepted): type 1 before Berlin, type 2 before London, type 4 before Prague
  (type 3 before Cancun was already refused). ETC consensus is unchanged. `eth_config` on an ETH chain whose head
  is before Shanghai answers `current: null`, as go-ethereum does, instead of a block-numbered entry with Olympia's
  precompiles; a head timestamp of 0 is read as it is (it was replaced by the wall clock, which answered the last
  scheduled fork as current on a genesis-at-0 chain). `admin_nodeInfo` and the start-up milestone line name the fork "London" on ETH chains instead of
  "Olympia".
