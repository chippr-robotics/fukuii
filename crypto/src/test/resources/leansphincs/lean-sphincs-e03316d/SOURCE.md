# leanSPHINCS known answers at lean-sphincs e03316d

The scheme EIP-8141 @ 2a8d5a46 (hegota-devnet-0) names for `LEANSPHINCS_VERIFIER` is `formal/Scheme/Spec.lean` of
ethereum/lean-sphincs at e03316dff00781c6e11a9ddaba15d3f6b63a87d5. Every file here comes from that commit, or from
the fixtures EELS filled for the same devnet, by the scripts in `scripts/leansphincs-vectors/`. Files are not edited;
re-pin by replacing the directory. Extracted and generated 2026-12-12.

Verify lines are `label expected pk msg sig` in hex: `pk` 36 bytes (`P || root`), `msg` the scheme's 36-byte
message, `sig` 5,646 bytes, `expected` 1 or 0. Before writing a verify line, every script checks it against
lean-sphincs `evm/sphincs.py` (the Python port of Spec.lean, run unmodified); all agree.

| File | Source at e03316d | Lines |
|---|---|---|
| `spec-lean.txt` | `formal/Tests/Spec.lean`: `publicKey`/`signature` (seed `80..9f`, message `a0..c3`) and its two `#guard` negatives (reversed message, last bit flipped); `highPublicKey`/`highSignature` (top leaf 2^18 - 1); `sum341Signature`, built as the file builds it; `rootBitPublicKey`/`rootBitSignature`. The truncated and extended `highSignature` guards are length cases, made in the test | 6 |
| `spec-lean-keygen.txt` | `formal/Tests/Spec.lean`: seed, message, `P`, `prf`, `root`, `keptRoot`, `surrogates`, the first WOTS secret and `wotsPk` of top leaves 0 and 1023, `R0`, `R`, `publicKey` | 13 |
| `evm-t-sol.txt` | `evm/test/LeanSphincs.t.sol`: the 35 `test_python_*` vectors (`check` = 1, `refused` = 0); `pk` is the 18 high bytes of the `P` and `root` words, `msg` is `m0` and the 4 high bytes of `m1` (the low bytes are asserted zero) | 35 |
| `fixtures-hegota-devnet-v0.1.0.txt` | Not lean-sphincs: `fixtures_hegota-devnet.tar.gz` of `tests-hegota-devnet@v0.1.0` (sha256 `481361a8c4e6accde005a3bf47bd14576a31c9dc331aa5d7bc9533c41a6e1f39`; EELS `devnets/hegota/0` @ 58942c65), `blockchain_tests`. Every PROOF frame targeting 0x81a3 with a 5,746-byte input gives `(pk, msg || 00000000, sig)`, a zero `msg` replaced by the signature hash; the transaction hashes recomputed from those signature hashes matched all 9,647 frame-transaction receipts. Lines are `label verdict expected pk msg sig source`: `accepted-block` (17) means a block the fixture accepts carries the input, so the claim held and `expected` must be 1; `rejected-only` (28) means only rejected blocks carry it, and `expected` is sphincs.py's answer (1 only for `account_rejects_other_claims.forger_other_key`, rejected for another reason) | 45 |
| `differential.txt` | `evm/sphincs.py` on random inputs from `random.Random(0x81415646)`: 4 standard-profile keys, 8 signatures, 178 verify cases (8 accepted); format in `LeanSphincsDifferentialSpec` | 178 cases |

EELS does not run Spec.lean: it verifies with leanVM through `py-lean-pq==0.23.0b3`. leanVM itself was run on every
verify line here on 2026-12-12 (`scripts/leansphincs-vectors/leanvm_check.py`): it gives the expected answer on all
264, and its `from_seed` and `sign` reproduce Spec.lean's and sphincs.py's keys and signatures byte for byte. The
record, and the verifier-level vectors, are in `src/test/resources/eip8141/lean-sphincs-e03316d/SOURCE.md`.

## Commands

From a directory of your own, with lean-sphincs checked out at e03316d and the fixtures unpacked:

```
python3 -I scripts/leansphincs-vectors/extract_kats.py <lean-sphincs> <out dir>
python3 -I scripts/leansphincs-vectors/extract_fx.py <lean-sphincs>/evm/sphincs.py \
    <fixtures>/blockchain_tests <out dir>/fixtures-hegota-devnet-v0.1.0.txt
python3 -I scripts/leansphincs-vectors/gen_differential.py <lean-sphincs>/evm/sphincs.py <out dir>/differential.txt
```

The first two take about a minute and a half; the third about ten minutes (pure-Python Keccak, two processes).
