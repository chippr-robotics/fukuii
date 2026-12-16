## 🦗 fukuii v0.15.0 is out
Everything since 0.14.0 (114 changes). No fork is scheduled on ETC mainnet, Mordor, ETH mainnet, Sepolia or Hoodi, so there is no upgrade deadline.

**Read before upgrading**
• Every chain loads through the chain registry: a `custom-chains-dir` file that reuses a built-in key (`etc-chain.conf`, `hegota-devnet-0`, ...) stops the start. `fukuii chains validate <dir>` checks a directory first.
• `fukuii runtime` is gone: one process per chain.
• Every node opens an admin listener on `localhost:8560`; two nodes on one host need distinct `fukuii.admin.port`.
• ETC: a replacement transaction needs a 10% higher price.

**New**
⛏️ **Stratum in the node (ETC, Mordor)**: ASIC and GPU miners connect to fukuii directly, EthProxy and EthereumStratum/1.0.0 on one port, solo mining, vardiff, abuse policy, TUI Mining view. Off by default. Verified with a lab Etchash ASIC: 9.5 h, about 3,100 blocks.
🧭 **ETC Fork 1 and Fork 2 have their EIPs**: Fork 1 = EIP-1153, 5656, 6780, 7702 and zero-base-fee 1559; Fork 2 keys are refused until the draft settles. No activation block yet: the blocks come later.
🧪 **hegota-devnet-0 built in (ETH)**: `fukuii hegota-devnet-0` with a Hegotá consensus client. Frame transactions (EIP-8141), leanSPHINCS signatures, EIP-7851 and EIP-8151, tested live: a fukuii validator proposed block 5,152 with 46 frame transactions, canonical on the devnet.

**Security and fixes**
🔐 Includes the 0.14.80 fix for GHSA-h8p4-7v37-4vc7 (ETH proposers, blob sidecars)
• EIP-3607 on every chain: a sender with code is refused
• `eth_syncing` reports `false` at the head on a post-merge node
• Osaka blob payloads build in under 0.1 s, down from about 3.5 s

📝 Notes: https://docs.fukuii.com/releases/0.15.0/
⬇️ https://github.com/chippr-robotics/fukuii/releases/tag/v0.15.0
JAR, zip, tgz (JDK 25+), `ghcr.io/chippr-robotics/fukuii:0.15.0` · Verify with `SHA256SUMS.txt`
