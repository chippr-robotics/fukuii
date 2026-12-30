# MCP Integration

Fukuii's Model Context Protocol server is part of the node: enable the `mcp` namespace and point a client at
`http://localhost:8546/mcp`. [Fukuii MCP Server](../MCP.md) is the reference: enabling it, connecting Claude Code, other
HTTP clients and stdio clients, the tools, resources and prompts, and security.

This page used to hold a plan for a separate MCP server process in front of the JSON-RPC API. That server was not built;
the one in the node replaced it.

## Writing a client of your own

Use an MCP SDK rather than raw HTTP. With the TypeScript SDK (`@modelcontextprotocol/sdk`):

```javascript
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";

const client = new Client({ name: "my-agent", version: "1.0.0" });
await client.connect(new StreamableHTTPClientTransport(new URL("http://localhost:8546/mcp")));

const { tools } = await client.listTools();
const block = await client.callTool({ name: "get_block", arguments: { block: "latest" } });
console.log(block.content[0].text);
```

- List the tools instead of assuming them: an Ethereum node does not have the proof-of-work tools.
- Read the tools' annotations. `destructiveHint: true` marks the managed-miner writes; ask a person before each call.
- A result with `isError: true` carries the reason in its text. It is not a protocol error.
- For fields to parse, read the resources: they are JSON. The tools' text is written for a model and may change.
- What the tools do not cover (logs, contract calls, sending a transaction, the pool) is in the
  [JSON-RPC API](JSON_RPC_API_REFERENCE.md) on the same port, under its own namespaces.
