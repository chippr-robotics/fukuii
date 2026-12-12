# EIP-8141 transaction hash vectors

- File: `tx-hash-vectors.json`, verbatim copy of `assets/eip-8141/transaction-hash-vectors.json`
- Source: ethereum/EIPs at commit 2a8d5a46, the revision hegota-devnet-0 pins (spec 033 FR-018), fetched from
  `https://raw.githubusercontent.com/ethereum/EIPs/2a8d5a46/assets/eip-8141/transaction-hash-vectors.json`
- sha256: 3a5360d7a05b1139e922e84ea5a9d1f4efe0c6f032a3a99df54b395c5316200d
- Contents: 5 vectors (no-proofs, empty-proof, mixed, replace-sighash-proof, replace-explicit-proof): the raw typed
  transaction, its signature hash, the ordered proof digests, the witness hash and the identifying hash; the mixed
  vector also gives the signing preimage. Every payload carries the empty `nonce_keys` list (`0xc0`) after the chain
  id. They test hashing, not proof validity (EIP-8141 "Test Cases").

Replaces `eips-75fa26cc/` (the six-item payload of EIPs PR-12714 @ 75fa26cc). A re-pin replaces this directory and the
pin recorded in `docs/specifications/FRAME-TRANSACTIONS.md` together.
