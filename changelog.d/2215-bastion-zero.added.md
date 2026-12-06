- **Bastion and Olympia Zero gate their EIPs on ETC (#2215, spec 032 slice 4, B-696).** Scheduled on no shipped
  chain; every shipped chain conf runs as before. A chain conf that sets `bastion-{block-number,timestamp}` gets
  ECIP-1130's EVM set from that block: TLOAD/TSTORE (EIP-1153), MCOPY (5656), CLZ (7939), SELFDESTRUCT only in the
  creating transaction (6780), the BLS12-381 precompiles at 0x0b-0x11 (2537), P256VERIFY at 0x100 (7951) and the
  MODEXP changes (7823, 7883). One that sets `olympia-zero-{block-number,timestamp}` gets the EIP-1559 header and
  type-2 transactions with the base fee pinned to 0 (ECIPs PR #592): the header field is required and must be 0,
  BASEFEE returns 0, the gas limit has no elasticity at activation, and no base fee is burned or credited. Either may
  come first, or both at once. Olympia Zero is refused beside a reachable `olympia-block-number`.
  - EIP-2935 (the parent hash written to the history contract) and EIP-7935 (the 60 M gas target) are no longer
    switched on by Olympia: no ETC fork carries them. `eth_config`'s ETC Olympia entry no longer lists
    `historyStorage`.
  - ECIP-1100 MESS's second window no longer falls back to `olympia-block-number`; it opens only at
    `mess.ecbp1100-reactivate-block-number` (gorgoroth now declares it at 10^18, as etc and mordor do).
  - A Bastion + Olympia Zero devnet conf for testing: `src/test/resources/spec032/devnet`.
