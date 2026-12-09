# EIP-8141 transaction hash vectors

- File: `tx-hash-vectors.json`, verbatim copy of `assets/eip-8141/transaction-hash-vectors.json`
- Source: ethereum/EIPs PR-12714 (lightclient/EIPs) at commit 75fa26cc, the revision spec 032 slice 8 pins
- sha256: 5f61507613fd741165b7a7013dc1831c51526d68649f603408fad222076ef3ac
- Contents: 5 vectors (no-proofs, empty-proof, mixed, replace-uncommitted, replace-committed): the raw typed
  transaction, its signature hash, the ordered proof digests, the witness hash and the identifying hash; the mixed
  vector also gives the signing preimage. They test hashing, not proof validity (EIP-8141 "Test Cases").

A re-pin replaces this directory and the pin recorded in `docs/specifications/FRAME-TRANSACTIONS.md` together.
