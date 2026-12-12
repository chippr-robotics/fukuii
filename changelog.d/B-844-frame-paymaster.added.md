- **The pool takes EIP-8141 paymasters and deploy frames, and evicts in the EIP's order (B-844).** From
  `bogota-timestamp` (ETH only; dormant on every shipped chain) a frame transaction whose validation prefix pays
  through a `pay` frame, or deploys the sender's code in a `deploy` frame, is admitted from local submission or a
  reorganisation once its prefix passes the simulation: inside the deploy frame only, a creation of the sender and
  writes to the sender's storage are allowed, and the sender must end with code. Every payer's pending `max_fee` is
  reserved against its balance; a paymaster with code is used by one pending transaction at most; a sponsor without
  code is bound by the reservation alone. The reservation moves with a replacement that changes the payer, is
  released when the transaction leaves the pool (mined, replaced, evicted) and taken again by a reorganisation, also
  for a sender that has no account yet; a replacement the pool refuses leaves the transaction it would replace
  pooled. At a new head each payer keeps its highest-ranked transactions its balance covers; a full frame capacity
  (1,024 slots of 32 KiB) evicts the nearest expiry, then the lowest tip; and a transaction three consecutive payload
  builds find unpaid, on three parents, is evicted (a payload that includes it starts the count again). A peer's
  paymaster or deploy prefix is refused, without dropping the peer, until peers' code-running prefixes are opened
  (spec 033 T007 P6; B-858).
