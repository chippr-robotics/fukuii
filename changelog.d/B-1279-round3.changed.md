- **The MCP tools say why, not only what (B-1279).** `get_transaction` shows the access list, the EIP-7702
  authorizations, the intrinsic gas and on request the whole input; a failed transaction is run again on its state to
  say what ended it (out of gas, a revert with its reason, an invalid operation), as block import ran it and its block,
  one at a time and bounded in gas and time. `get_block` lists its transactions a line each, in pages. `mcp_node_status`
  starts with a verdict and its thresholds, which notes without alarm what is usual at home (few peers, no public
  address, WARN lines), and tells a miner when the next epoch begins. `mcp_node_info` shows the memory of the process
  and the host, the size of the DAG files, every crypto library, and the network's configured name. `mcp_chain_activity`
  shows gas per second of recent imports.
  - `get_block` with `transactions` lists 50 at a time by default, with `limit` and `offset`; before, up to 200 hashes.
  - In `fukuii://peers/connected`, `listening` is the address the socket is bound to; the new `toldToPeers` is the one
    peers are told.
