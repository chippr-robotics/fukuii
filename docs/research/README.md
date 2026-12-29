# Research notes

Dated research written to inform a decision. A note records what was known and what was decided on its date; it is
not kept in step with the code or with upstream drafts afterwards, so check anything it says before relying on it.
Each note marks which statements its author read in a source and which were reported or estimated.

| Note | Date | Outcome |
| --- | --- | --- |
| [Post-quantum keys in the keystore: options](post-quantum-keystore-options.md) | 2026-12-22 | The keystore is not extended for post-quantum keys while upstream is unsettled; fukuii verifies only. On-node signing later, once standards settle (B-1129) |
| [Post-quantum at the network layer](post-quantum-network-layer.md) | 2026-12-22 | No adopted spec to implement. Docker images stay on the latest LTS JDK (B-1132); hybrid TLS on the listeners is the next step (B-1127) |
| [ZK provers: integration patterns](zk-prover-interop.md) | 2026-12-28 | Kept as research, to be revisited; no work started. Recommends serving witnesses to external provers first (spec 017), then a guest (019); leanVM is a separate, consensus-critical track |

Related: [frame transactions](../specifications/FRAME-TRANSACTIONS.md), the specification of what fukuii implements.
