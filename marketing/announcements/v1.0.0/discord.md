## 🦗 fukuii v1.0.0 is out
**Every existing node must sync again, once.** 1.0.0 stores the state in a new layout. Later releases upgrade in place.

**Read before upgrading**
• **ETH mainnet: be synced on 1.0.0 before 2027-01-26 14:40 UTC.** Amsterdam activates then, and 0.16.0 stops following the chain.
• **ETH, Sepolia, Hoodi: set `fukuii.sync.do-snap-sync = true` first.** It is off by default there, and the node would execute every block from genesis.
• An old data directory is refused and left unchanged. Delete its `rocksdb` folder; keep `node.key` and the keystore.
• With a consensus client, update that too. Lighthouse needs v9.0.0 or later before 2027-01-07.
• ETC and Mordor: no fork is scheduled.

**New**
⚡ **Faster sync**: empty to following the head in 3 h 04 min on Sepolia (8 vCPU cloud VM) and 20 min on Mordor (4 cores, SATA SSD). One run each.
🗄️ **Archive reads at any depth**: balances, storage and calls at every block since the node's history began. For ETC, Mordor and the testnets.
🤖 **MCP server**: AI assistants can read your node's blocks, contracts, logs and pool. Off by default: add `mcp` to the RPC `apis`.
📦 **Installers**: `.deb` for Ubuntu, `.msi` for Windows.

**Correctness and hardening**
• Validators can re-org out a late block and still get a payload
• Stricter Engine API input checks, in line with go-ethereum
• One bad peer can no longer stall the header download
• Key files are readable by their owner only

**Not tested yet**: following ETH mainnet at the head, and an ETC mainnet SNAP sync.

📝 Notes: https://docs.fukuii.com/releases/1.0.0/
⬇️ https://github.com/chippr-robotics/fukuii/releases/tag/v1.0.0
JDK 25+ (JAR: use the command on the release page), `ghcr.io/chippr-robotics/fukuii:1.0.0` · Verify with `SHA256SUMS.txt`
