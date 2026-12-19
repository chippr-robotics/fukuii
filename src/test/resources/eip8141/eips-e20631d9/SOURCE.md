# EIP-8141 transaction hash vectors

- File: `tx-hash-vectors.json`, verbatim copy of `assets/eip-8141/transaction-hash-vectors.json`
- Source: ethereum/EIPs at commit e20631d9, the revision hegota-devnet-1 pins, fetched with
  `gh api 'repos/ethereum/EIPs/contents/assets/eip-8141/transaction-hash-vectors.json?ref=e20631d9'`. Identical to
  `tests/bogota/eip8141_frame_transactions/transaction_hash_vectors.json` of execution-specs PR-4209 @ 23830a19.
- sha256: 2bd2aa6e3eb9b80fc72bee3c1abace789221ba64cc7f680c9d0453fdc2bf6f80
- Contents: 11 vectors (no-proofs, empty-proof, mixed, replace-sighash-proof, replace-explicit-proof,
  variable-sighash, variable-32-40, variable-40-32, wide-40, literal-40, literal-41): the raw typed transaction, its
  32-byte and 40-byte signature hashes (`sigHash`, `wideSigHash`, SHAKE256 at this pin), the ordered proof digests,
  the witness hash and the identifying hash; the mixed vector also gives the signing preimage, and the last three
  their resolved claims. Proof frames carry the variable-length claim `k || m || key || msg` (EIPs PR-12931).

Replaces `eips-2a8d5a46/` (fixed 64-byte claims). A re-pin replaces this directory and the pin recorded in
`docs/specifications/FRAME-TRANSACTIONS.md` together.
