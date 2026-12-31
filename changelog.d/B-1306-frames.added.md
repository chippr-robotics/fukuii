- **The MCP tools find operations of the default account code (B-1306).** `find_transactions` takes the actions `set_key`
  and `vouch` beside `set_delegate`, and finds what `get_transaction` shows by these names. Both say what a frame asks
  for, not that it happened: the operation holds only where the sender had no code or was a keyed account. A vouch is
  told as given or withdrawn, and a set-delegate to the zero address or the default account as one that is refused.
