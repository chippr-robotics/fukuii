- **Dormant `bogota-timestamp` for Hegotá's execution-layer fork (B-697, spec 032 slice 7).** A chain config may set
  `bogota-timestamp` (genesis `bogotaTime`, go-ethereum `BogotaTime`); no shipped chain does. Bogotá enters the fork id
  after Amsterdam and before BPO3, in go-ethereum's order; inherits its blob parameters like Amsterdam (it has no
  `blob-schedule` entry of its own); runs Amsterdam's EVM rules until EIP-8141 lands; and is listed by `eth_config`,
  the console's fork timeline, the Ephemery genesis mapper and hive's `HIVE_BOGOTA_TIMESTAMP`. A config that sets it
  without `amsterdam-timestamp`, before Amsterdam or after BPO3 is refused at start. Engine API methods are unchanged.
