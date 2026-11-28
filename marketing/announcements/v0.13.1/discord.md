## 🦗 fukuii v0.13.1 is out
0.13.0 (the 0.12.x series, now on main) plus one Docker fix. No hard fork and no fork-schedule change on any chain.

**Docker: use 0.13.1, not 0.13.0.** 0.13.0's images write the chain into the container layer, not the `/app/data` volume. Fixed in `ghcr.io/chippr-robotics/fukuii:0.13.1` (Cosign-signed) and `chipprbots/fukuii:0.13.1`.

**Read before upgrading**
• A plaintext JSON-RPC, WebSocket, Engine API or metrics listener on a non-loopback interface refuses to start. Set `tls.enabled = true`, or `allow-insecure-bind = true` on purpose.
• Metrics binds `localhost`; remote Prometheus needs `fukuii.metrics.interface`.
• Docker keeps RPC on the container's loopback. To publish it: `FUKUII_RPC_INTERFACE=0.0.0.0` plus TLS or the opt-out.
• `eth_call` returns -32000 for a failed frame (out of gas, invalid opcode), as geth does.
• Some Grafana series now end in `_total`. Update your own alerts.
• Allow 180 s for a clean stop (`stop_grace_period`, `TimeoutStopSec`).
• CVE-2026-114938 mitigated. Library consumers: rebuild on Scala 3.9.
• From 0.11.x, also: per-transport RPC namespaces, WS allowed origins, Engine API on by default on ETH chains (`<datadir>/jwt.hex`), no sample TLS keystore.

**New since 0.12.1**
🔐 Mutual TLS on JSON-RPC, TLS on Engine API and metrics, reload without restart (spec 030)
🪟 ETH chains run on Windows: blst backend for the BLS12-381 precompiles
⛏️ ETC checkpoint archive: a fresh node starts at block 25,808,558
🧪 Hive suites and EEST Amsterdam are required merge gates
• RPC: `safe`/`finalized` on PoS, EIP-1898 `requireCanonical`, `newHeads`/`logs` follow fork choice

The unified state layout (spec 018) stays off by default; its live gates run on this release.

⬇️ https://github.com/chippr-robotics/fukuii/releases/tag/v0.13.1
JAR, zip, tgz (JDK 25+) · Verify with `SHA256SUMS.txt` · Notes: <https://github.com/chippr-robotics/fukuii/blob/main/docs/releases/0.13.0.md>
