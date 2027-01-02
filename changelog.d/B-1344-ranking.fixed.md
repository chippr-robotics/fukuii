- **A full transaction pool keeps the transactions that pay most (B-1344).** It used to drop the one unused for
  longest. Now the one least likely to be in a coming block leaves: one that waits for an earlier nonce or cannot be
  paid for first, then a sender's 17th and later, then the lowest paying. A new transaction that ranks no higher than
  those is refused with "transaction underpriced", and a sender may have 64 from peers waiting for an earlier nonce.
