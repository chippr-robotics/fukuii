# Interactive Tools

## Node Configurator

**[Node Configurator](configurator.md)** builds a node configuration file interactively.

- **Every setting**: the full list is generated from the shipped `src/main/resources/conf/base/*.conf`, with each
  default and the comment that documents it, so the configurator cannot offer a key the node does not read.
- **Examples to tune**: Mordor quick start, ETC full node, ETC archive, ETC solo miner, Sepolia with a consensus
  client, Ethereum mainnet, RPC behind a reverse proxy, low-resource host, private/consortium network.
- **Checks**: the start-up refusals the node itself applies (a listener off loopback without TLS, an ETH-family chain
  without the Engine API, mining on proof of stake, port clashes) and advice (sensitive namespaces exposed, archive
  with SNAP, history expiry on ETC), most with a one-click fix.
- **Export**: a `.conf` that includes the network preset and holds only what changed, plus the start command for the
  release launcher or Docker. Import an existing file, or share a configuration as a link.

The schema behind it is regenerated with `scripts/docs/config-schema.sh`; CI checks it is current.

## Related Documentation

- [Node Configuration](../runbooks/node-configuration.md) - Configuration system and reference
- [Operating Modes](../runbooks/operating-modes.md) - Understanding different node types
- [First Start](../runbooks/first-start.md) - Initial setup guide
