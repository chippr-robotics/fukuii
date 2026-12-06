- **The local ENR `eth` fork id follows the chain head (B-701).** The entry was built once at start-up, so after a
  fork activated (a block fork, or an ETH timestamp fork) discovery kept advertising the old fork hash and `next`
  until restart, and peers that filter on it could drop the node. The head is now checked every 15 s and, when the
  fork id changed, the discv4 and discv5 ENRs are re-signed with sequence + 1, as go-ethereum does; an unchanged fork
  id leaves the sequence alone. Peers learn the new sequence from the enr-seq in our Pongs; fukuii also pings its
  bonded peers (at most 8 at once) so they pull the record sooner. `updateExternalAddress` no longer drops the `eth`
  entry, the discv5 ENR now carries one, and the discv4 sync Pong reports the live ENR sequence.
