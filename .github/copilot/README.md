# Fukuii MCP configuration for GitHub Copilot

`mcp.json` points GitHub Copilot at the MCP server of a Fukuii node running on the same machine
(`http://localhost:8546/mcp`). It lists no tools or resources: the client reads those from the node, so they are always
the ones it has.

## Set up

1. Start the node with the `mcp` namespace on its HTTP listener:

   ```bash
   fukuii -Dfukuii.network.rpc.http.apis=eth,net,web3,fukuii,mcp
   ```

2. Add the server to your client. Copilot does not read `.github/copilot/mcp.json` by itself.

   - **VS Code**: put this in `.vscode/mcp.json` (the outer key is `servers`), or run "MCP: Add Server":

     ```json
     { "servers": { "fukuii": { "type": "http", "url": "http://localhost:8546/mcp" } } }
     ```

   - **Copilot CLI**: copy the `fukuii` entry of `mcp.json` into `~/.copilot/mcp-config.json`, or use `/mcp add`.

   Copilot's cloud agent runs on GitHub's machines and cannot reach a node on yours.

3. Ask, for example: "What is the state of my Fukuii node?"

## If it does not connect

| Symptom | Cause |
|---|---|
| Connection refused | The node is not running, or `fukuii.network.rpc.http.port` is not 8546 |
| 404 | `mcp` is not in `fukuii.network.rpc.http.apis` |
| 403 | The request carries an `Origin` that `cors-allowed-origins` does not list |

[docs/MCP.md](../../docs/MCP.md) has the tools, resources, prompts and security notes.
