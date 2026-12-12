- **The pool takes EIP-8141 frame transactions from local submission (B-844, spec 033 T007 P3).** Where Bogotá is
  active (ETH from `bogota-timestamp`; dormant on every shipped chain), `eth_sendRawTransaction` admits a type-0x06
  transaction whose validation prefix the pool can evaluate without running code: proof frames to a protocol verifier,
  an optional expiry verifier frame at its canonical code, and the sender's `self_verify` by the default code, from a
  sender without code that pays for itself. The pool keeps one pending frame transaction per sender, replaced only with
  both `max_fee` and the tip raised 10%, needs a balance of `max_fee`, and drops one at a new head past its deadline or
  that spends its nonce or gives its sender code. It returns the transaction hash, and the payload builder includes
  it. Deploy frames, paymasters, contract verifiers, senders with code and blob-carrying frame transactions are refused
  with a message saying what the pool does not take yet. Frame transactions are not gossiped yet: the node neither
  announces, serves nor fetches them, and refuses one from a peer. The pool no longer prices a frame transaction's gas
  as a call's intrinsic gas, and holds its execution and state reservations against the block gas limit apart, as
  block validation does. ETC, Mordor, mainnet and Sepolia are unchanged.
  The payload builder selects a frame transaction only when its `max_fee` covers the block's base fee (and blob base
  fee), and prunes one after a failed build by its own two gas reservations, not its `max_gas`.
