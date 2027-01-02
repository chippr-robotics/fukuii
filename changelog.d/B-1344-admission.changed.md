- **The pool holds a peer's transaction to the gas and size rules of one submitted to this node (B-1344).** It must fit
  the head's gas limit, EIP-7825's gas cap and EIP-3860's init code limit; one back from a reorganised block must fit
  the head's gas limit. A transaction over 128 KB, or a blob transaction over 1 MiB with its blobs, is refused, as
  go-ethereum and core-geth do. Frame transactions keep their own size limits.
