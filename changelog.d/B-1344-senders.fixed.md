- **A pooled transaction leaves once the chain has used its nonce (B-1344),** also when another transaction used it. At
  each new head the pool reads the accounts of its blocks' senders, and some of the others in turn.
