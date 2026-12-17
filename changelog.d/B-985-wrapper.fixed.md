- **engine_newPayload refuses a blob transaction in its network form (B-985).** A payload transaction must be the
  canonical encoding of the transaction it decodes to; a type-3 transaction carrying its sidecar (the EIP-4844 or
  EIP-7594 network wrapper) is answered INVALID with `TYPE_3_TX_WITH_FULL_BLOBS` and a null latest valid hash, before
  the block-hash check. `eth_sendRawTransaction` and the transaction pool still accept the network form.
