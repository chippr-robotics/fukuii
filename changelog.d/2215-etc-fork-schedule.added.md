- **ETC fork schedule by block number or timestamp (#2215, spec 031 slice 1).** A chain config may schedule the ETC
  forks Bastion, Olympia Zero and Frames with `<fork>-block-number` or `<fork>-timestamp`
  (`bastion`, `olympia-zero`, `frames`). The node refuses a schedule the fork id cannot express: both keys for one
  fork, Bastion and Olympia Zero of different kinds, Frames before or without both, or any of the keys on an ETH
  chain. A scheduled fork enters the EIP-2124/6122 fork id. No shipped chain sets a key, and no EIP is gated on the
  schedule yet, so nothing changes on ETC, Mordor or any ETH network.
