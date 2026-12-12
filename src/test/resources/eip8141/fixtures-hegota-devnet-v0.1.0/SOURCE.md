# Frame-pool admission vectors from tests-hegota-devnet@v0.1.0

Whole EIP-8141 frame transactions (`0x06 || rlp(payload)`, hex) taken from the blocks of the
`tests-hegota-devnet@v0.1.0` fixture release (`fixtures_hegota-devnet.tar.gz`, sha256
`481361a8c4e6accde005a3bf47bd14576a31c9dc331aa5d7bc9533c41a6e1f39`; EELS `devnets/hegota/0` @ 58942c65; EIP-8141 @
2a8d5a46), `blockchain_tests/for_bogota/bogota/eip8141_frame_transactions/`. Read by `FramePoolAdmissionSpec`
(spec 033 T007, slice P2). Files are not edited; to re-pin, regenerate with
`python3 -I scripts/frame-pool-vectors/extract.py <unpacked fixtures> > frame-pool-vectors.txt`. Generated 2026-12-12.

Each line is `label source rawhex`, where `source` is the fixture file, the test id and the block index.

| Label | Lines | Meaning | Expected of the pool's pure rules |
|---|---|---|---|
| `claims-hold` | 174 | a tx in a block the fixture accepts that has a proof frame to `SECP256K1_VERIFIER` (`0x81a1`) or `LEANSPHINCS_VERIFIER` (`0x81a3`); one per test file and verifier kind (8 with leanSPHINCS) | no static violation; every protocol-verifier claim holds |
| `claim-fails` | 29 | the only tx of a block that `protocol_verifier_claims` or `protocol_verifier_gas` rejects (`TYPE_6_INVALID_FRAME_EXECUTION`); 12 with leanSPHINCS | no static violation; a protocol-verifier claim fails |
| `static-violation` | 49 | the only tx of a block that `frame_constraints`, `proof_frame_static_constraints`, `expiry_verifier_constraints` or `invalid_tx_fields` rejects with `TYPE_6_INVALID_FRAME_FORMAT` | a static violation |

The labels come from what the fixture says about the block, not from fukuii; a vector the spec finds misjudged is a
finding against fukuii's rules or against the label's inference, to be read case by case.
