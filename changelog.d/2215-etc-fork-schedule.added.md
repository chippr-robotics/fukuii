- **ETC fork schedule by block number or timestamp (#2215, spec 032 slice 1, B-693).** A chain config may schedule the
  ETC forks Bastion, Olympia Zero and Frames with `<fork>-block-number` or `<fork>-timestamp` (`bastion`,
  `olympia-zero`, `frames`). The node refuses a schedule the fork id cannot express: both keys for one fork, Bastion
  and Olympia Zero of different kinds, Frames before or without both, or any of the keys on an ETH chain. A scheduled
  fork enters the EIP-2124/6122 fork id, and the Bastion and Olympia Zero rules activate on it when it is set. Frames is
  scheduled but not yet active. No shipped chain (ETC mainnet, Mordor) sets a key.
