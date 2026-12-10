## 🦗 fukuii v0.14.0 is out
Everything since 0.13.1 (81 commits). Hoodi nodes must upgrade before Amsterdam; no fork is scheduled on ETC mainnet or Mordor.

**Upgrade first**
⏰ **Hoodi (ETH)**: Amsterdam activates 2026-12-15 19:12:24 UTC. An older release stops following Hoodi at the first Amsterdam block; the consensus client must be Gloas-ready too.
🔐 **Security (ETC and ETH)**: includes the 0.13.25 consensus fixes (4 published advisories). If you ever used the old sample TLS keystore, treat it as compromised (GHSA-2hxp-g38m-9mc2).

**Read before upgrading**
• ETH custom confs: `olympia-block-number` becomes `london-block-number` (old key read for one more release); out-of-order forks refuse to start, as in go-ethereum.
• ETC custom confs: the retired `olympia-block-number` refuses to start unless absent or 10^18.
• ETC and Mordor fork id `next` is now empty, as in core-geth; fork hashes unchanged.

**New for operators**
🗄️ **History expiry** (ETC and ETH, off by default): `fukuii.history.chain` = `merge`/`prague`/`osaka` (ETH), `spiral` (ETC, Mordor), `pivot` or `<number>:<hash>`; a prune frees the space
⛏️ **ETC mining parity**: `eth_getWork`, `eth_submitWork` and `pending` act as core-geth's
🧭 **Mordor checkpoint** pinned at block 17,488,374

**Correctness and hardening**
• EVM words are four 64-bit limbs, not BigInt: fewer allocations, byte-identical results (spec 021)
• Blob txs gossip between fukuii nodes again on eth/72 (ETH)
• Locally submitted txs no longer age out of the pool after 2 min
• `debug_trace*` and `eth_feeHistory` match the reference clients

**Groundwork, not active**
• ETC Fork 1 / Fork 2 config keys (`etc-fork-1-*`, `etc-fork-2-*`): nothing is scheduled on ETC mainnet or Mordor
• EIP-8141 frame transactions (ETH): dormant behind `bogota-timestamp`, which no public chain sets

⬇️ https://github.com/chippr-robotics/fukuii/releases/tag/v0.14.0
JAR, zip, tgz (JDK 25+), `ghcr.io/chippr-robotics/fukuii:0.14.0` · Verify with `SHA256SUMS.txt`
