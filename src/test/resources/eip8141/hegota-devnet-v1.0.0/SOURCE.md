# EIP-8141 transaction hash vectors

- File: `tx-hash-vectors.json`, verbatim copy of `tests/bogota/eip8141_frame_transactions/transaction_hash_vectors.json`
- Source: ethereum/execution-specs at tag `tests-hegota-devnet@v1.0.0` (370d8cba), the release hegota-devnet-1 runs
- sha256: 33f051bd585dd38e52647605f652e9414e47ebf6448b02f866c6f79e38736874
- Contents: 11 valid vectors and 2 invalid ones (`mixed-stripped`, `elided-flag-set`): the raw typed transaction, its
  signing preimage, its 32-byte and 40-byte signature hashes (`sigHash`, `wideSigHash`), its transaction hash (`txHash`,
  equal to `sigHash`; fukuii's identifying hash is still the older one, B-1010), `payloadHash` (keccak of the typed
  encoding) and, for three, their resolved claims.

Replaces `eips-e20631d9/`, whose signature hashes elided a proof to the RLP list `[claim, len(proof)]`. A re-pin
replaces this directory and the pin recorded in `docs/specifications/FRAME-TRANSACTIONS.md` together.
