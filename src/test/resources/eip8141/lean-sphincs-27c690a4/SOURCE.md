# LEANSPHINCS_VERIFIER inputs at lean-sphincs 27c690a4

Vectors for EIP-8141's `LEANSPHINCS_VERIFIER` (`0x81a3`) as ethereum/EIPs#12932 defines it for hegota-devnet-1 (open;
head 4cebdca7c381465dfe83f761be46786e8c63489c): the input is `40 || 40 || pk (40) || msg (40) || signature (6772)`,
6,854 bytes, the message is passed unchanged, there is no `key == keccak256(pk)` check, and the gas is 23,500. The
scheme is `formal/Scheme/Spec.lean` of ethereum/lean-sphincs at 27c690a43fef4df2077002ab50bbbd0fd5c79f49. Unlike the
scheme vectors in `modules/crypto/src/test/resources/leansphincs/lean-sphincs-27c690a4/` (not on the root test
classpath), these are whole verifier inputs, so the length bytes and the layout are covered as well. Files are not
edited; re-pin by replacing the directory. Generated 2026-12-18. It replaces `lean-sphincs-e03316d` (hegota-devnet-0).

`expected` is the PR's `leansphincs_verifier` with leanVM as `leansphincs_verify`: the Python bindings
`py-lean-pq==0.25.0` (leanVM bindings-v0.25.0, tag target 9e2be15fa108cebd2b374f20e7e5955af6cacdbf; `PROTOCOL_VERSION`
12), wheel `py_lean_pq-0.25.0-cp312-cp312-manylinux2014_x86_64.manylinux_2_17_x86_64.whl`, sha256
`645e682eb8ac904615b3cd7394cd42fed1db40637b033ba5f950df0beb28c9d0`, installed from PyPI into a throwaway venv.

| File | Source | Lines |
|---|---|---|
| `eip-mixed-signatures.txt` | ethereum/EIPs `assets/eip-8141/mixed-signatures.json` at 4cebdca7 (sha256 `1b1211edb7a56706ffd215833f88830d28b9847d7f381cade7a4a096d22cc4d1`): the one PROOF frame of `rawTransaction` targeting `0x81a3` (execution limit 23,600), its resolved claim `resolvedClaims[1]` (the frame's 40 zero `msg` bytes replaced by `wideSigHash`), then its proof. leanVM and lean-sphincs `evm/sphincs.py` both accept it | 1 |
| `leanvm-verifier.txt` | leanVM alone: 4 keys from `SphincsSecretKey.from_seed` on seeds from `random.Random(0x81a36772)`, 2 random 40-byte messages each, signed directly; per signature the valid input and 18 changes (one byte XORed in a length byte, the message's first 32 bytes and its last 8, `PK.seed`, `PK.root`, the randomizer, FORS, and each layer's counter, chains and path; another message; another key). Format in `ProtocolVerifiersSpec` | 152 cases, 8 accepted |

## Commands

With a venv that has `py-lean-pq==0.25.0` (`python3 -m venv <v> && <v>/bin/pip install --only-binary=:all:
py-lean-pq==0.25.0`) and the EIP asset fetched at the PR head:

```
<v>/bin/python -I scripts/leansphincs-vectors/extract_eip_mixed.py <mixed-signatures.json> <out dir>/eip-mixed-signatures.txt
<v>/bin/python -I scripts/leansphincs-vectors/gen_leanvm.py <out dir>/leanvm-verifier.txt 4 2
```

Both take a second or two and are deterministic. `gen_leanvm.py <out> 64 4` makes a larger corpus that
`ProtocolVerifiersSpec` reads from `LEANSPHINCS_LEANVM_CORPUS=<out>`; it is not committed.
