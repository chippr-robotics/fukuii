- **MCP and log texts that misled (B-1279).** DAG sizes are all in MiB, so two epochs differ; the address bound and the
  one told to peers are apart; `mcp_recent_logs` says since when it keeps lines and why a WARN can come at log level
  ERROR; the two blacklist counts are explained. The warning for a node that found no public address names the detection
  mode, what it tried and the setting to change, where it named STUN and HTTPS probes the default mode never makes.
- **Text from strangers in MCP answers (B-1279).** Peer client names, contract strings, revert reasons, miner names and
  node errors lose escape sequences and characters that are not drawn (bidirectional, zero-width and tag characters,
  variation selectors, line separators), where only control characters became `?`. The peer-to-peer and discovery bind
  addresses are left out where `mcp` is served beyond loopback.
