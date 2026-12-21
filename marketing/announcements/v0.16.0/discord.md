## 🦗 fukuii v0.16.0 is out
Everything since 0.15.0 (75 changes). No fork is scheduled on ETC mainnet, Mordor, ETH mainnet, Sepolia or Hoodi, so there is no fork deadline. No resync, no on-disk format change.

**Read before upgrading**
• A fatal error now exits with status 1: run the node under systemd, Docker or another supervisor.
• `fukuii hegota-devnet-0` is gone: devnets live on their own branches and images.
• ETC fork keys renamed: `etc-fork-1-*` → `wasp-*`, `etc-fork-2-*` → `stinger-*`, no alias. Neither fork is scheduled.
• Kanela agent removed: drop `-javaagent:kanela-agent` from custom launch lines.
• Archive nodes: allow about 320 MiB extra heap per block being imported.

**New**
⚡ **Regular sync about +50%**: through ETC's 2016 DoS range, 1,257-1,429 blocks/hour on 0.15.0 vs 2,024 on a development build at default settings, with RSS down from 3.7-5.8 GB to about 2.9 GB. One host (4 cores, SATA SSD), one block range, ±10% noise; not a full-sync time. Parallel Ethash seal checks, senders recovered ahead of import, 3.5-3.8x faster secp256k1 recovery.
🗄️ **Archive writes less**: only trie nodes each block's final root reaches. Estimated 40-60% fewer node writes, not yet measured; see `db.archive.state.*`.
🎉 **Fork activation banner** in the log and TUI.

**Security and fixes**
🔐 Includes the 0.15.8 fix for GHSA-qxjx-2258-9xc4 (ETH Engine API payload validation). ETH nodes on 0.15.7 or older: upgrade.
• RPC input bounded: nesting, GraphQL size, hex quantities; JSON-RPC 2.0 envelope
• Deep nested calls no longer stall import (EVM on 16 MiB stacks)
• `eth_subscribe logs` sends removed logs on a reorg

📝 Notes: https://docs.fukuii.com/releases/0.16.0/
⬇️ https://github.com/chippr-robotics/fukuii/releases/tag/v0.16.0
JAR, zip, tgz (JDK 25+), `ghcr.io/chippr-robotics/fukuii:0.16.0` · Verify with `SHA256SUMS.txt`
