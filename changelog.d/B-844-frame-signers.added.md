- **The pool tracks the addresses a frame transaction's validation prefix recovers with ECRECOVER, and limits how many
  pending transactions depend on one (B-844).** From `bogota-timestamp` (ETH only; dormant on every shipped chain),
  under EIP-8151, each address a simulated prefix's ECRECOVER recovers (but `tx.sender`) is recorded with its code
  class: permitted (no code, or an EIP-7702 delegation) or rejected (any other code, an ECDSA-disabled `0xef0101`
  delegation included). At a new head the prefix is simulated again only when a recorded class changed, either way;
  before, a prefix that called ECRECOVER was simulated again at every head. Pending transactions per recovered address
  are capped in two shares: recoveries over the transaction's own signature hash (`txPool.frame-signers.sig-hash-share`,
  16) and a smaller share for any other digest (`other-digest-share`, 4), where a higher-ranked transaction may displace
  the lowest; a `pay` frame's recoveries are counted the same way, once per paymaster. A transaction over the limit is
  refused ("in-flight transaction limit reached for recovered signer"), without dropping a peer, and its count is
  released however it leaves the pool. The numbers are fukuii's policy, pending the maintainers' decision: EIP-8151
  gives none, and go-ethereum has no such limit. A peer's prefix that runs code is refused until B-858 lands (spec 033
  T007 P7).
