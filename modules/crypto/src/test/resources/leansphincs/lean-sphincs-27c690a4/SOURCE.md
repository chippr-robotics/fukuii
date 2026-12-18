# leanSPHINCS known answers at lean-sphincs 27c690a4

The 160-bit scheme EIP-8141 names for `LEANSPHINCS_VERIFIER` on hegota-devnet-1 (ethereum/EIPs#12932, open, head
4cebdca7c381465dfe83f761be46786e8c63489c) is `formal/Scheme/Spec.lean` of ethereum/lean-sphincs at
27c690a43fef4df2077002ab50bbbd0fd5c79f49: n 20, hypertree heights 5, 5, 20, FORS 17 trees of height 10, WOTS+C 40
chains of 16 with digit sum 375, context `leanSPHINCS:160-v1`, 40-byte key and message, 6,772-byte signature. leanVM
bindings-v0.25.0 (tag target 9e2be15fa108cebd2b374f20e7e5955af6cacdbf) implements the same scheme. Every file here comes
from that lean-sphincs commit, by the scripts in `scripts/leansphincs-vectors/`. Files are not edited; re-pin by
replacing the directory. Extracted and generated 2026-12-18. It replaces `lean-sphincs-e03316d` (144-bit,
hegota-devnet-0).

Verify lines are `label expected pk msg sig` in hex: `pk` 40 bytes (`P || root`), `msg` the scheme's 40-byte message,
`sig` 6,772 bytes, `expected` 1 or 0. Before writing a verify line, every script checks it against lean-sphincs
`evm/sphincs.py` (the Python port of Spec.lean, run unmodified); all agree.

| File | Source at 27c690a4 | Lines |
|---|---|---|
| `spec-lean.txt` | `formal/Tests/Spec.lean`: `publicKey`/`signature` (seed `80..9f`, message `a0..c7`) and its two `#guard` negatives (reversed message, last bit flipped); `highPublicKey`/`highSignature` (index `0x3ffffcdf`, top leaf 2^20 - 1); `sum376Signature`, built as the file builds it; `rootBitPublicKey`/`rootBitSignature`. The truncated and extended `highSignature` guards are length cases, made in the test | 6 |
| `spec-lean-keygen.txt` | `formal/Tests/Spec.lean`: seed, message, `P`, `prf`, `root`, `keptRoot`, `surrogates`, the first WOTS secret and `wotsPk` of top leaves 0 and 1023, `R0`, `R` (`R0 + 876`), `publicKey` | 13 |
| `evm-t-sol.txt` | `evm/test/LeanSphincs.t.sol`: the 37 `test_python_*` vectors (`check` = 1, `refused` = 0); `pk` is the 20 high bytes of the `P` and `root` words, `msg` is `m0` and the 8 high bytes of `m1` (the low bytes are asserted zero) | 37 |
| `differential.txt` | `evm/sphincs.py` on random inputs from `random.Random(0x81416772)`: 4 standard-profile keys, 8 signatures, 178 verify cases (8 accepted); format in `LeanSphincsDifferentialSpec` | 178 cases |

There is no fixture file: `tests-hegota-devnet@v1.0.0`, the first EEST release for this scheme, is not tagged yet.

## leanVM (2026-12-18)

leanVM was run on every verify line here (`scripts/leansphincs-vectors/leanvm_check.py`) through its Python bindings
`py-lean-pq==0.25.0` from PyPI (wheel `py_lean_pq-0.25.0-cp312-cp312-manylinux2014_x86_64.manylinux_2_17_x86_64.whl`,
sha256 `645e682eb8ac904615b3cd7394cd42fed1db40637b033ba5f950df0beb28c9d0`; `PROTOCOL_VERSION` 12), installed into a
throwaway venv, never into the repository. Results are in the table below.

| Compared | Inputs | Result |
|---|---|---|
| leanVM `sphincs_verify` against the expected answers | `spec-lean.txt` 6, `evm-t-sol.txt` 37, `differential.txt` 178 | 221 / 221 agree |
| leanVM `SphincsSecretKey.from_seed` and `sign` against Spec.lean and sphincs.py | Spec.lean's seed `80..9f` and message `a0..c7`; the 4 keys and 8 signatures of `differential.txt` | public keys and signatures byte-identical |

## Commands

From a directory of your own, with lean-sphincs checked out at 27c690a4:

```
python3 -I scripts/leansphincs-vectors/extract_kats.py <lean-sphincs> <out dir>
python3 -I scripts/leansphincs-vectors/gen_differential.py <lean-sphincs>/evm/sphincs.py <out dir>/differential.txt
<venv with py-lean-pq==0.25.0>/bin/python -I scripts/leansphincs-vectors/leanvm_check.py <out dir>
```

The first takes about 20 seconds; the second about twelve minutes (pure-Python Keccak, two processes); the third a
few seconds. All are deterministic.
