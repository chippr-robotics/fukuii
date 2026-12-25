- **A block that fails on its gas because this node lacks a contract's code is retried, not called invalid (B-070).**
  Regular sync looks for the missing code in the state the block was executed on. Since the unified state layout it had
  looked in a store that no longer holds the state, so it never found any and took the block for invalid.
