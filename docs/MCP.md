# Fukuii MCP Server

## Overview

Fukuii includes Model Context Protocol (MCP) support integrated into its existing JSON-RPC infrastructure. The MCP methods are available via the standard JSON-RPC endpoints (HTTP on port 8546 and WebSocket on port 8552 by default, and the IPC socket), alongside traditional Ethereum JSON-RPC methods.

This integration enables AI assistants and other intelligent agents to interact with, monitor, and manage the Fukuii node through a standardized protocol using the same robust, production-tested infrastructure that powers the Ethereum JSON-RPC API.

## What is MCP?

The Model Context Protocol (MCP) is an open standard that enables AI assistants to securely connect to external data sources and tools. It provides a unified way for AI systems to:

- **Execute Tools**: Perform actions like querying node status or managing peers
- **Access Resources**: Read node state, configuration, and blockchain data
- **Use Prompts**: Access pre-defined conversation templates for common operations

For more information, visit the [Model Context Protocol specification](https://github.com/modelcontextprotocol).

## Enabling MCP Support

MCP methods are exposed through the JSON-RPC API. To enable them, add "mcp" to the enabled APIs of the transport you
use. HTTP and WebSocket serve `eth`, `net`, `web3` and `fukuii` by default, so the list below is the default plus `mcp`:

### Configuration

Add to your `application.conf` or `fukuii.conf`:

```hocon
fukuii.network.rpc {
  http.apis = "eth,net,web3,fukuii,mcp"
}
```

(`ws.apis` and `ipc.apis` work the same way; `fukuii.network.rpc.apis` sets one list for every transport. The value
is a comma-separated string.)

Or via command-line parameter:
```bash
fukuii -Dfukuii.network.rpc.http.apis=eth,net,web3,fukuii,mcp
```

The MCP tools answer from the node's own state; they do not need `personal`, `debug` or `admin`. Every tool is
read-only except the five managed-miner write tools (`stratum_miner_*`, below), which are refused unless
`fukuii.network.rpc.mcp.miner-writes = true`.

With stratum enabled (an ETC or Mordor node), the stratum tools make `mcp` carry what the `pool` namespace carries:
miner login addresses, worker names and the managed miners' pool URLs and users. Serve `mcp` on loopback or IPC, or
with client certificates, as you would `pool`; a non-loopback HTTP or WebSocket endpoint serving `mcp` logs a warning
at startup. With `miner-writes = true`, every start logs an INFO line saying so, and a WARN for each non-loopback HTTP
or WebSocket endpoint that serves `mcp`.

### Miner write opt-in

```hocon
fukuii.network.rpc.mcp {
  # default false: stratum_miner_point_here, _restore, _restart, _enable_pool and _disable_pool are refused and
  # nothing is sent to the miner
  miner-writes = true
}
```

A miner write also needs the miner's own `write = true` in `fukuii.mining.stratum.managed-miners`, and a miner that
answered its last poll. The writes are the TUI's `miner` action's functions (`ManagedMiners`): each is sent once and
never retried. A refused or failed write answers `isError: true` with the reason.

Each write has a 15 s deadline for the whole call: its wait for the miner (a poll may hold it), every cgminer call,
and the poll that follows, which is skipped where too little of the deadline is left. That is below the HTTP server's
20 s request timeout (the Pekko HTTP default, `pekko.http.server.request-timeout`, which the node does not set), so
the caller hears how the write ended:

- not started by the deadline: refused, with "nothing was sent";
- failed past the deadline after a command may have reached the miner: `isError: true` with
  `outcome unknown: read stratum_miner before any retry`. Read it before calling again.

While a write to a miner runs, a second write to the same miner is refused at once ("a write to <name> is in
flight: nothing was sent"), so a client that retries cannot queue a duplicate. `stratum_miner_restart` is not
idempotent.

Each stratum tool takes only the arguments its input schema lists; another, or one of the wrong type, is refused.
Text from a miner, the config or the caller is shown with control characters as `?` and long fields cut.

## Using the MCP API

### JSON-RPC Integration

MCP methods follow the same JSON-RPC 2.0 protocol as standard Ethereum methods. You can call them via:

**HTTP/HTTPS** (`network.rpc.http.port`, default 8546):
```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "mcp_initialize",
    "params": [{}]
  }'
```

**WebSocket** (`network.rpc.ws.port`, default 8552; the WebSocket listener is off until `network.rpc.ws.enabled = true`):
```javascript
const ws = new WebSocket('ws://localhost:8552');
ws.send(JSON.stringify({
  jsonrpc: "2.0",
  id: 1,
  method: "tools/list",
  params: []
}));
```

### Integration with AI Assistants

For AI assistants like Claude Desktop, you can create a simple proxy script that converts stdio to HTTP JSON-RPC:

```bash
#!/bin/bash
# mcp-proxy.sh
while IFS= read -r line; do
  curl -s -X POST http://localhost:8546 \
    -H "Content-Type: application/json" \
    -d "$line"
done
```

Then configure Claude Desktop:
```json
{
  "mcpServers": {
    "fukuii": {
      "command": "/path/to/mcp-proxy.sh"
    }
  }
}
```

## Available MCP Methods

### Initialize

**Method:** `mcp_initialize`

Initialize the MCP session and retrieve server capabilities.

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "mcp_initialize",
  "params": [{}]
}
```

Response:
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "protocolVersion": "2025-11-25",
    "capabilities": {
      "tools": {},
      "resources": {},
      "prompts": {}
    },
    "serverInfo": {
      "name": "Fukuii ETC Node MCP Server",
      "version": "1.0.0"
    }
  }
}
```

### Tools

#### List Tools

**Method:** `tools/list`

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "tools/list",
  "params": []
}
```

#### Call Tool

**Method:** `tools/call`

```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "method": "tools/call",
  "params": [{
    "name": "mcp_node_status",
    "arguments": {}
  }]
}
```

Available tools (`tools/list` returns each with its `inputSchema` and `annotations`: `readOnlyHint`, and for the
miner writes `destructiveHint: true`):

| Tool | What it does |
|---|---|
| `mcp_node_status` | Node status: sync state, peers, best block |
| `mcp_node_info` | Version, network, build |
| `mcp_blockchain_info` | Best block, total difficulty, genesis |
| `mcp_sync_status` | Sync mode and progress |
| `mcp_peer_list` | Connected peers |
| `mcp_etherbase_info`, `mcp_mining_rpc_summary` | How to set the coinbase; the mining RPC methods |
| `get_block`, `get_transaction`, `get_account` | Block header, transaction location, account state |
| `detect_reorg`, `convert_units`, `get_etc_emission`, `get_etc_forks`, `get_chain_config` | ETC chain helpers |
| `stratum_status` | `pool_status`, plus the workers' hashrate estimate and the quiet re-send and fresh-job counters |
| `stratum_workers` | `pool_workers`; arguments `login`, `limit`, `offset` as the RPC takes them |
| `stratum_found_blocks` | `pool_foundBlocks`; arguments `fromHeight`, `limit` |
| `stratum_bans` | `pool_bans`; arguments `limit`, `offset` |
| `stratum_miners` | The managed miners as their last poll found them, with active pool and point-here record |
| `stratum_miner` | One managed miner (`name`): pools, devices, temperatures, fans, point-here record |
| `stratum_miner_point_here` | Write: point miner `name` at this node's plaintext `ethproxy` listener as `<coinbase>.<name>` (`expect_url`, `expect_user`: its active pool as `stratum_miner` showed it). It takes no URL or user: for another pool, use the TUI's `miner` action |
| `stratum_miner_restore` | Write: switch `name` back to the pool point-here recorded, and remove this node's pool where point-here added it |
| `stratum_miner_restart` | Write: restart `name`'s cgminer |
| `stratum_miner_enable_pool`, `stratum_miner_disable_pool` | Write: enable or disable pool `pool` of `name` (`expect_url`, `expect_user`: that pool as shown) |

The stratum reads go through the `pool` namespace's own service and encoders, so they answer what `pool_*` answers.
Where stratum is off, the chain is not ETC, the node's role does not run stratum (only `ingest` does), or no managed
miner is registered, each read answers that in text and does not fail. A pool URL is never shown with a
`user:password@` written into it. The MCP tools have no stratum service writes (ban, unban, kick, drain, resume): those
are `admin_stratum*` methods. Of the TUI's miner actions, `addpool`, `switchpool`, `removepool` and `restore forget`
are not MCP tools.

### Resources

#### List Resources

**Method:** `resources/list`

```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "method": "resources/list",
  "params": []
}
```

#### Read Resource

**Method:** `resources/read`

```json
{
  "jsonrpc": "2.0",
  "id": 5,
  "method": "resources/read",
  "params": [{
    "uri": "fukuii://node/status"
  }]
}
```

Available resources:
- `fukuii://node/status` - Node status as JSON
- `fukuii://node/config` - Node configuration
- `fukuii://blockchain/latest` - Latest block information
- `fukuii://peers/connected` - Connected peers
- `fukuii://sync/status` - Sync status

### Prompts

#### List Prompts

**Method:** `prompts/list`

```json
{
  "jsonrpc": "2.0",
  "id": 6,
  "method": "prompts/list",
  "params": []
}
```

#### Get Prompt

**Method:** `prompts/get`

```json
{
  "jsonrpc": "2.0",
  "id": 7,
  "method": "prompts/get",
  "params": [{
    "name": "mcp_node_health_check",
    "arguments": {}
  }]
}
```

Available prompts:
- `mcp_node_health_check` - Comprehensive node health check
- `mcp_sync_troubleshooting` - Troubleshoot sync issues
- `mcp_peer_management` - Manage peer connections
- `mcp_mining_operations` - Validate the mining RPC endpoints
- `mcp_stratum_health_check` - Check the stratum service and its managed miners with the read-only tools
- `mcp_stratum_miner_window` - Point a managed miner at this node for a bounded window and restore it, confirming each
  write

## Security Considerations

Since MCP methods are integrated into the JSON-RPC API, they benefit from all existing security features:

- **Authentication**: client certificates (mutual TLS). With `fukuii.network.rpc.http.tls.client-auth = "need"` (or
  `ws.tls`), only clients holding a certificate from the profile's truststore connect; an identity rule in
  `fukuii.network.rpc.client-identities` can grant `mcp` to one certificate only. There is no password or API-key
  authentication
- **CORS**: Configure CORS settings in `fukuii.network.rpc.http.cors-allowed-origins`
- **Rate Limiting**: Per-IP rate limiting via `fukuii.network.rpc.http.rate-limit` (off by default: `enabled = false`)
- **HTTPS**: `fukuii.network.rpc.http.tls { enabled = true, profile = "<name>" }` with a profile under
  `fukuii.tls.profiles` (the deprecated `mode = "https"` with a `certificate` block is removed in 0.13.0)
- **API Control**: `mcp` is opt-in per transport (`fukuii.network.rpc.http.apis`, `ws.apis`, `ipc.apis`)

**Production Recommendations:**
1. Keep the listener on `localhost` (the default), or enable TLS for all external access: a non-loopback listener
   without TLS refuses to start unless its `allow-insecure-bind = true` is set
2. Use client certificates (`client-auth = "need"`) for callers on other hosts
3. Configure appropriate CORS restrictions
4. Enable only required APIs
5. Monitor rate limits and adjust as needed

See the [TLS Operations runbook](runbooks/tls-operations.md) for profiles, mutual TLS and identity rules.

## Example Interactions

### Check Node Health

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "tools/call",
    "params": [{
      "name": "mcp_node_status",
      "arguments": {}
    }]
  }'
```

### Read Node Configuration

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "resources/read",
    "params": [{
      "uri": "fukuii://node/config"
    }]
  }'
```

### Get Troubleshooting Prompt

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "prompts/get",
    "params": [{
      "name": "mcp_sync_troubleshooting"
    }]
  }'
```

## Architecture

The MCP implementation leverages Fukuii's existing infrastructure:

- **McpService**: Service class that handles MCP operations
- **JsonRpcController**: Routes MCP methods alongside eth/web3 methods
- **Actor Integration**: Queries PeerManagerActor and SyncController for real node state
- **JSON Encoding**: Uses the same json4s encoders/decoders as other JSON-RPC methods

Benefits of this approach:
- Reuses battle-tested JSON-RPC infrastructure
- Automatic authentication, rate limiting, and security
- HTTP and WebSocket support out of the box
- Consistent with existing Ethereum JSON-RPC patterns
- Easy to extend with new MCP methods

## Future Enhancements

Planned improvements include:

1. **Real Node State Integration**: Connect to actual actor refs for live data
2. **Write Operations**: Tools for configuration changes and peer management (the managed-miner writes, opt-in, are
   the first)
3. **Event Subscriptions**: WebSocket notifications for blockchain events
4. **Enhanced Authentication**: OAuth/JWT integration for AI assistants
5. **Advanced Diagnostics**: More detailed debugging and profiling tools
6. **Batch Operations**: Execute multiple MCP operations efficiently

## Contributing

We welcome contributions to enhance the MCP integration! Areas for improvement include:

- Integration with actual node state via actors
- Additional tools for node management
- More comprehensive resource providers
- Additional prompts for common scenarios
- Performance optimizations
- Documentation improvements

See [CONTRIBUTING.md](CONTRIBUTING.md) for guidelines on contributing to Fukuii.

## References

- [Model Context Protocol Specification](https://github.com/modelcontextprotocol)
- [MCP Introduction](https://modelcontextprotocol.io/docs/2026-07-28/getting-started/intro)
- [JSON-RPC 2.0 Specification](https://www.jsonrpc.org/specification)
- [Fukuii Documentation](https://docs.fukuii.com/)

