# Connect an AI agent to your node

A fukuii node has an [MCP](https://modelcontextprotocol.io) server built in. An agent such as Claude Code or Codex
connects to it, reads the node and its chain, and answers questions like "is my node healthy?" or "what happened to this
transaction?". This page takes you from a running node to a first answer. What each tool does and returns, and the
security model, are in [Fukuii MCP Server](../MCP.md).

**If you are the agent** that was told to connect: do step 1 only with your user's consent, since it changes the node's
configuration and needs a restart. Never bind the port to a public address, and never set `miner-writes`.

## 1. Serve `mcp` on the node

It is off by default. Add it to what the HTTP listener serves, then restart the node:

```hocon
fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,mcp"
```

Leave `interface` as it is: the listener is on `localhost`, port 8546.

| Namespace | An agent needs it? | What it grants |
|---|---|---|
| `mcp` | Yes, and nothing else | Reads of the node (peers and their addresses, versions, warnings and errors from the log), the chain, the transaction pool, contract calls. No keys, no signing, no sending |
| `admin`, `miner`, `debug`, `personal` | No | Control of the node, its miner and its keys, for every caller of the listener. Do not add them for an agent |

The tools that change a mining rig (Ethereum Classic only) are refused unless
`fukuii.network.rpc.mcp.miner-writes = true`. Leave that off. If you ever need it, read [Miner write opt-in](../MCP.md#miner-write-opt-in) first.

## 2. If the node is on another host

Leave the listener on `localhost` and reach it through an SSH tunnel. The one case in which it may listen on the network
is TLS with `client-auth = "need"`, where nobody connects without a certificate you issued. Either way step 3 uses
`http://localhost:8546/mcp`, as if the node were local.

Never let other hosts reach the listener over plain HTTP, or over TLS with `client-auth` at `none` or `want`. The
WebSocket port (8552) and the Engine API (8551) stay closed too: an agent needs neither.

**SSH tunnel.** Keep this running while the agent works:

```bash
ssh -N -L 8546:localhost:8546 user@node.example.org
```

If your own port 8546 is taken, use another one on the left (`-L 18546:localhost:8546`), and `18546` in the URL.

**Client certificate.** Set the node up with `client-auth = "need"` as in
[TLS operations](../runbooks/tls-operations.md#a-test-ca-server-and-client-certificates-mtls), and let the firewall admit
only the hosts that need the port. We found no documented way to give any of the clients below a certificate for an MCP
server, so let `socat` hold it and point the client at localhost:

```bash
# once: the certificate and its key in one PEM file that only you can read
(umask 077; openssl pkcs12 -in fukuii-client-agent.p12 -passin file:fukuii-client-agent.password \
  -nodes -out agent.pem)

# while the agent works; the host must be a DNS name of the node's certificate
socat TCP-LISTEN:8546,bind=127.0.0.1,fork,reuseaddr \
  OPENSSL:node1.internal:8546,cert=agent.pem,cafile=fukuii-ca.crt
```

While it runs, every program on your machine can use that certificate through the port. Give the certificate a
[rule](../runbooks/tls-operations.md#identity-rules-grant-namespaces) that grants `mcp` and no more.

## 3. Add it to your client

Each client is shown as its own documentation had it on 2026-12-29.

### Claude Code

```bash
claude mcp add --transport http --scope user fukuii http://localhost:8546/mcp
claude mcp list
```

`claude mcp list` shows `fukuii` as connected. `--scope user` makes it available in all your projects; without it, only
in the directory you are in. ([Claude Code: MCP](https://code.claude.com/docs/en/mcp))

### Claude Desktop

Do not add the node as a custom connector: Claude calls connectors from Anthropic's servers, which would need your node
on the public internet
([Claude help](https://support.claude.com/en/articles/11175166-get-started-with-custom-connectors-using-remote-mcp)).
A local server in `claude_desktop_config.json` is a command that Claude Desktop starts, so join it to the node's IPC
socket. Turn the socket on; this setting serves `mcp` alone there:

```hocon
fukuii.network.rpc.ipc {
  enabled = true
  apis = "mcp"
}
```

Then add this to `claude_desktop_config.json`, and quit and restart Claude Desktop. **Settings > Developer > Edit
Config** opens the file. It is in `~/Library/Application Support/Claude/` on macOS, `%APPDATA%\Claude\` on Windows and
`~/.config/Claude/` on Linux.

```json
{
  "mcpServers": {
    "fukuii": {
      "command": "socat",
      "args": ["-", "UNIX-CONNECT:/path/to/datadir/fukuii.ipc"]
    }
  }
}
```

For a node on another host, SSH can carry it. The login must work without a password prompt, `socat` must be on the
node's host, and `user` must be the user the node runs as, since only that one may open the socket:

```json
{
  "mcpServers": {
    "fukuii": {
      "command": "ssh",
      "args": ["-T", "user@node.example.org", "socat", "-", "UNIX-CONNECT:/path/to/datadir/fukuii.ipc"]
    }
  }
}
```

([MCP: connect to local servers](https://modelcontextprotocol.io/docs/develop/connect-local-servers))

### Codex

In `~/.codex/config.toml`, which the Codex CLI, its IDE extension and the ChatGPT desktop app share:

```toml
[mcp_servers.fukuii]
url = "http://localhost:8546/mcp"
```

`codex mcp list` shows it, and `/mcp` inside Codex. ([Codex: MCP](https://learn.chatgpt.com/docs/extend/mcp))

### Cursor

In `~/.cursor/mcp.json`, or `.cursor/mcp.json` in a project:

```json
{
  "mcpServers": {
    "fukuii": { "url": "http://localhost:8546/mcp" }
  }
}
```

([Cursor's MCP page, now in the Grok Build documentation](https://docs.grok.com/build/agents-window/mcp))

### VS Code

For Copilot in all your workspaces, `~/.copilot/mcp-config.json`; for one workspace, `.mcp.json` at its root:

```json
{
  "mcpServers": {
    "fukuii": { "type": "http", "url": "http://localhost:8546/mcp", "tools": ["*"] }
  }
}
```

Or run **MCP: Add Server** from the Command Palette. VS Code's older `.vscode/mcp.json`, with `servers` in place of
`mcpServers`, is for its deprecated Local harness.
([VS Code: MCP configuration](https://code.visualstudio.com/docs/agents/reference/mcp-configuration))

## 4. Check it with one question

Ask the agent:

> Use the fukuii tools: is my node healthy, and which network is it on?

It should call `mcp_node_status` and answer with a verdict, the network and the best block. An answer without a tool
call proves nothing. Without a client, this asks the node the same:

```bash
curl -s http://localhost:8546/mcp -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"mcp_node_status"}}'
```

Then try "which block was the newest yesterday at 14:00 UTC?" or a transaction's hash. The server also has
[prompts](../MCP.md#prompts) for the usual checks; in Claude Code type `/` and look for `fukuii`.

## 5. Teach the agent the routine (optional)

The repository has a skill, `fukuii-mcp-operator`: which tool answers what, the order to look in, and what to ask you
before. Read it, then install it for Claude Code:

```bash
mkdir -p ~/.claude/skills/fukuii-mcp-operator
curl -fsSL -o ~/.claude/skills/fukuii-mcp-operator/SKILL.md \
  https://raw.githubusercontent.com/chippr-robotics/fukuii/main/.claude/skills/fukuii-mcp-operator/SKILL.md
```

A 404 means that no release has the file yet: put `staging` in place of `main` in the address, or copy the file from a
checkout of the repository.

For Codex, put the same file in `~/.agents/skills/fukuii-mcp-operator/`.
([Claude Code: skills](https://code.claude.com/docs/en/skills),
[Codex: skills](https://learn.chatgpt.com/docs/build-skills))

## When it does not work

| What you see | Why | What to do |
|---|---|---|
| Connection refused | The node is not running, listens on another port, or the tunnel is down | Try the `curl` above on the node's own host, then on yours |
| 404 | The listener does not serve `mcp`, or the path is wrong | Check `http.apis` and the restart, and that the URL ends in `/mcp`; with client certificates, the rule's `apis` |
| 403 | The request has an `Origin` that is not allowed: the client runs in a browser | Use a client that is not a web page, or add that one origin to `fukuii.network.rpc.http.cors-allowed-origins`. Do not allow all |
| 405 | A GET. The server answers POST only, and offers no event stream | Set the client's transport to HTTP (Streamable HTTP), not SSE |
| 429 | `http.rate-limit` is on, and clients send several requests at once. Through a tunnel all callers count as one | Use the IPC socket, or a listener without the limit |
| TLS handshake fails | No client certificate, or one the node's truststore does not know | [TLS operations](../runbooks/tls-operations.md) |
| A tool answers `NOT_SYNCED`, `BUSY` or another code | The connection works; the node says why it cannot answer | [Errors an agent can act on](../MCP.md#errors-an-agent-can-act-on) |
| Mining tools are missing | The node is on an Ethereum network, which has none | Nothing |
