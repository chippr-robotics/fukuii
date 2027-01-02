# Skills ↔ node validation

These skills drive the node **as implemented today**, so every interface they
name is cross-checked against the source on the branch. This file records the
method and how to re-run it when the node changes.

> Re-run this whenever the JSON-RPC surface, CLI, or config schema changes
> (e.g. after touching `JsonRpcController.scala`, `cli/CliCommands.scala`, or
> `src/main/resources/conf/`). A skill that references a removed/renamed
> interface is a bug.

## How to re-validate

```bash
# 1) Every RPC method named in a skill must be registered in the controller
grep -rhoE '\b(eth|admin|miner|net|fukuii|qa|web3|rpc|personal|debug)_[a-zA-Z]+' .claude/skills/ | sort -u
grep -rhoE '"(eth|admin|miner|net|fukuii|qa|web3|rpc|personal|debug)_[a-zA-Z]+"' \
  src/main/scala/com/chipprbots/ethereum/jsonrpc/JsonRpcController.scala | tr -d '"' | sort -u
# (diff the two; every referenced method must appear in the controller list)

# 2) Every MCP tool name must exist in McpTools.scala or McpStratumTools.scala (prompts in McpPrompts.scala)
grep -rhoE '\b(mcp_[a-z_]+|stratum_(status|workers|found_blocks|bans|miners?)(_[a-z_]+)?)\b' .claude/skills/ | sort -u
grep -rhoE '\b(get_(block|transaction|account|gas_price|txpool|logs|chain_config|fork_schedule|etc_emission)|call_contract|estimate_gas|check_chain_links|convert_units)\b' .claude/skills/ | sort -u
grep -hE 'val name = ' src/main/scala/com/chipprbots/ethereum/jsonrpc/mcp/*.scala
grep -E '^  val [A-Za-z]+ = "stratum_' src/main/scala/com/chipprbots/ethereum/jsonrpc/mcp/McpStratumTools.scala

# 3) Every `fukuii cli <cmd>` must be wired in CliCommands.scala
grep -nE 'Command\b' src/main/scala/com/chipprbots/ethereum/cli/CliCommands.scala

# 4) Every config key must exist under src/main/resources/conf/
#    (grep the key path in base/*.conf and the network templates)
```

## Result of the last run (branch base: `staging`)

| Surface | Referenced | Status |
| :-- | :-- | :-- |
| JSON-RPC methods (`admin_*`, `eth_*`, `miner_*`, `net_*`, `fukuii_*`, `web3_*`, `rpc_*`) | 41 distinct | **All present** in `JsonRpcController.scala` |
| MCP read tools (`mcp_node_status`, `mcp_sync_status`, `mcp_peer_list`, `mcp_blockchain_info`, `mcp_node_info`, `mcp_mining_status`, `mcp_recent_logs`, `mcp_chain_activity`) | 8 | **All present** in `McpTools.scala` / `McpOperatorTools.scala` |
| MCP prompts (`mcp_node_health_check`, `mcp_diagnose_transaction`) | 2 | **Present** in `McpPrompts.scala` (prompts, not tools) |
| MCP chain tools named in `fukuii-mcp-operator` (`get_block` with `time`, `get_transaction`, `get_account`, `get_gas_price`, `get_txpool`, `get_logs`, `get_fork_schedule`, `get_etc_emission`, `call_contract`, `check_chain_links`), and the 12 error codes | 10 | **All present** in `McpTools.scala` / `McpRpcTools.scala`; the codes in `McpToolError.scala` |
| MCP stratum tools (`stratum_status`, `_workers`, `_found_blocks`, `_bans`, `_miners`, `_miner`, `_miner_point_here`, `_miner_restore`, `_miner_restart`, `_miner_enable_pool`, `_miner_disable_pool`) and prompts (`mcp_stratum_health_check`, `mcp_stratum_miner_window`), B-896 | 13 | **All present** in `McpStratumTools.scala` / `McpPrompts.scala`; `fukuii.network.rpc.mcp.miner-writes` in `base/network.conf` |
| CLI (`generate-private-key`, `generate-key-pairs`, `derive-address`, `encrypt-key`, `generate-allocs`) | 5 | **All wired** in `CliCommands.scala` |
| Config keys (`network.rpc.*`, `sync.*`, `mining.*`, `network.server-address/discovery.port`) | 12 | **All present** under `conf/base/*.conf` |
| Doc/source links | 27 | **All resolve** (`conf/fukuii.conf` is the operator-supplied override, by design not a repo file) |

## Mismatches found between the legacy runbooks and the node — corrected in the skills

The validation surfaced several places where the existing prose runbooks have
drifted from the code. The skills use the **code's** truth and flag the drift:

1. **RPC port** — default is **`8546`** (`network.rpc.http.port`), not `8545` as
   some runbooks/MCP examples show. CONVENTIONS and skills use 8546.
2. **P2P port** — both server and discovery default to **`30303`**; the peering
   runbook's `9076` is stale. Corrected in `fukuii-peer-management`.
3. **RPC namespaces** — HTTP and WebSocket serve only `eth,net,web3,fukuii` by
   default (`network.rpc.http.apis` / `ws.apis`, each falling back to
   `network.rpc.apis`); IPC serves every production namespace (`ipc.apis`).
   `admin`, `personal`, `debug`, `qa` and `mcp` are opt-in over HTTP, so the
   skills that call `admin_*` or the MCP tools check `rpc_modules` first.
   Documented in CONVENTIONS.
4. **RPC TLS keys** — since spec 030 TLS is a profile under `fukuii.tls.profiles`
   named by a listener's `tls { enabled, profile, client-auth }` block. The nested
   `network.rpc.http.certificate { keystore-path, keystore-type, password-file }`
   with `mode = "https"` is deprecated (mapped to a profile until 0.13.0), and the
   flat `certificate-keystore-path` form never existed on the node. Corrected in
   `fukuii-tls-operations` and `fukuii-node-configuration`.
5. **`compact-database` CLI** — does **not** exist (only a commented example in
   `known-issues.md`). `fukuii-disk-management` explicitly says so instead of
   recommending it.
6. **Checkpoint service** — config-driven (`sync.checkpoint-sync-file` /
   `-url`), there is **no `checkpoint_*` RPC**. `fukuii-checkpoint-service`
   reflects this.

## Caveat

This validates that every interface a skill names **exists and is spelled
correctly** in the current source. It does not execute the skills against a live
node (no node is running in this environment). End-to-end behavioral validation
(start a node, run each skill's read path, dry-run the guarded writes) should be
done in a staging deployment before relying on the guarded-write steps in
production.
