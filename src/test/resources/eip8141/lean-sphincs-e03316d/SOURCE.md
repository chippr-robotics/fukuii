# LEANSPHINCS_VERIFIER inputs at lean-sphincs e03316d

Vectors for EIP-8141's `LEANSPHINCS_VERIFIER` (`0x81a3`) at EIP-8141 @ 2a8d5a46 (hegota-devnet-0), whose scheme is
`formal/Scheme/Spec.lean` of ethereum/lean-sphincs at e03316dff00781c6e11a9ddaba15d3f6b63a87d5. Unlike the scheme
vectors in `modules/crypto/src/test/resources/leansphincs/lean-sphincs-e03316d/` (not on the root test classpath), these are
whole verifier inputs, `key (32) || msg (32) || pk (36) || signature (5646)`, so the length check, the
`key == keccak256(pk)` check and the zero padding of `msg` are covered as well. Files are not edited; re-pin by
replacing the directory. Generated 2026-12-12.

`expected` is EELS's `leansphincs_verifier` (`devnets/hegota/0` @ 58942c65) with leanVM as the scheme: the Python
bindings `py-lean-pq==0.23.0b3` (the version EELS pins and fills the fixtures with; `PROTOCOL_VERSION` 6), installed
from PyPI into a throwaway venv, never into the repository.

| File | Source | Lines |
|---|---|---|
| `fixtures-hegota-devnet-v0.1.0-inputs.txt` | `fixtures_hegota-devnet.tar.gz` of `tests-hegota-devnet@v0.1.0` (sha256 `481361a8c4e6accde005a3bf47bd14576a31c9dc331aa5d7bc9533c41a6e1f39`), `blockchain_tests`: every distinct input of a PROOF frame targeting `0x81a3`, a zero `msg` replaced by the transaction's signature hash as the frame loop does. Lines are `label verdict expected length input source`; `accepted-block` (17) means a block the fixture accepts carries the input, so `expected` is 1; `rejected-only` (36) means only rejected blocks carry it. Every `expected` equals the same verifier with lean-sphincs `evm/sphincs.py` as the scheme, and every accepted-block input is accepted | 53 |
| `leanvm-verifier.txt` | leanVM alone: 4 keys from `SphincsSecretKey.from_seed` on seeds from `random.Random(0x81a35746)`, 2 random messages each, signed over `msg \|\| 00000000` as EELS's `LeanSphincsKey.sign_message` does; per signature the valid input and 17 changes (one byte XORed in the key, the message, `PK.seed`, `PK.root`, the randomizer, FORS, and each layer's counter, chains and path; another message; another key's pk with its own hash). Format in `ProtocolVerifiersSpec` | 144 cases, 8 accepted |

## leanVM differential (2026-12-12)

Run once, with the results below; nothing here needs leanVM to run the tests.

| Compared | Inputs | Result |
|---|---|---|
| leanVM `sphincs_verify` against the expected answers of the crypto module's vectors (`leanvm_check.py`) | `spec-lean.txt` 6, `evm-t-sol.txt` 35, `fixtures-hegota-devnet-v0.1.0.txt` 45, `differential.txt` 178 | 264 / 264 agree |
| leanVM `SphincsSecretKey.from_seed` and `sign` against Spec.lean and sphincs.py (`leanvm_check.py`) | Spec.lean's seed `80..9f` and message `a0..c3`; the 4 keys and 8 signatures of `differential.txt` | public keys and signatures byte-identical |
| EELS's verifier with leanVM against the same with sphincs.py (`extract_fx_inputs.py`) | the 53 fixture inputs | 53 / 53 agree |
| fukuii `ProtocolVerifiers.leanSphincs` against leanVM | the 53 fixture inputs and the 144 cases here (`ProtocolVerifiersSpec`) | agree |
| fukuii against leanVM on a larger batch, not committed: `gen_leanvm.py <out> 64 4`, passed to `ProtocolVerifiersSpec` with `LEANSPHINCS_LEANVM_CORPUS=<out>` | 64 keys, 256 signatures, 4,608 cases (256 accepted) | 4,608 / 4,608 agree |

leanVM refused every changed input and accepted every valid one; no input separated leanVM, sphincs.py, Spec.lean's
answers and fukuii.

## Commands

With a venv that has `py-lean-pq==0.23.0b3` (`python3 -m venv <v> && <v>/bin/pip install --only-binary=:all:
py-lean-pq==0.23.0b3`), lean-sphincs checked out at e03316d, and the fixtures unpacked:

```
<v>/bin/python -I scripts/leansphincs-vectors/leanvm_check.py modules/crypto/src/test/resources/leansphincs/lean-sphincs-e03316d
<v>/bin/python -I scripts/leansphincs-vectors/extract_fx_inputs.py <lean-sphincs>/evm/sphincs.py \
    <fixtures>/blockchain_tests <out dir>/fixtures-hegota-devnet-v0.1.0-inputs.txt
<v>/bin/python -I scripts/leansphincs-vectors/gen_leanvm.py <out dir>/leanvm-verifier.txt 4 2
```

The first takes a second, the second under a minute, the third two seconds. All three are deterministic.
