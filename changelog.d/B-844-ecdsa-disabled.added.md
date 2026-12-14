- **The pool refuses and evicts transactions from ECDSA-disabled senders (EIP-7851, B-844).** On chains where
  EIP-7851 is active (ETH from `bogota-timestamp`; dormant on every shipped chain), the pool refuses an
  ECDSA-authenticated transaction (types 0-4) whose sender's code is an `0xef0101` delegation, from
  `eth_sendRawTransaction` and from peers, with go-ethereum's `sender not an eoa` message. At each new head it evicts
  the pending transactions of a sender that the head has made ECDSA-disabled. ETC, Mordor, mainnet and Sepolia are
  unchanged (spec 033 T021).
