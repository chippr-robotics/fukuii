- **The EVM asks its config which EIPs are on, one flag per EIP (#2215, spec 032, B-695).** Internal, no behaviour
  change on any chain. Opcodes and precompiles read per-EIP flags (EIP-2929, 2200, 1283, the KZG, BLS12-381 and
  P256VERIFY precompiles, EIP-7823 and 7883) set by the fork that carries each EIP, instead of re-deriving the ETC or
  ETH fork from the block number; Amsterdam's single switch is split into one flag per execution EIP (2780, 7708,
  7778, 7928, 7954, 7976, 7981, 8037, 8038, 8246; 7843 and 8024 are read off the opcode table). On ETC the config is
  composed Spiral (or Olympia) → Bastion → Olympia Zero → Frames from the block's own number and timestamp; the three
  overlays are empty until the slices that schedule them. A test compares every flag and the precompile set with
  what the previous code derived, on every shipped chain conf at every fork boundary.
