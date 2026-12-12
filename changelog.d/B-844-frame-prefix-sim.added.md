- **The pool simulates an EIP-8141 validation prefix that runs code (B-844).** From `bogota-timestamp` (ETH only;
  dormant on every shipped chain) a frame transaction from a sender with code, or with a proof frame to a contract
  verifier, is admitted from local submission or a reorganisation once its prefix runs, through the frame loop block
  import runs, under the mempool's trace rules: banned opcodes (`SETSELFDELEGATE` included), no state write, no
  storage read outside the sender, no call to an empty or delegated (`0xef0100`, `0xef0101`) account, and the
  required approvals. Its dependency set is recorded, and a pooled one is simulated again at a head that changes it.
  A peer's such transaction is refused, without dropping the peer, until peers' code-running prefixes are opened
  (spec 033 T007 P5; B-858).
