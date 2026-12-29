# Elysium ML-DSA test vectors

Test resources for the ML-DSA precompiles (EIP-8355: `0x12`, `0x13`, `0x14`); nothing here ships. Every vector is pure
ML-DSA (not HashML-DSA), external interface. `<set>` is 44, 65 or 87.

| File | Upstream | Revision | Licence | Notes |
|---|---|---|---|---|
| `wycheproof/mldsa_<set>_verify_test.json` | C2SP/wycheproof `testvectors_v1/`, same names | `c0cfeee0654850a5f407628a00381e6e685227cd` | Apache-2.0 | byte-identical; 180, 210 and 241 cases |
| `acvp/ML-DSA-sigVer-FIPS204-<set>-pure.json` | usnistgov/ACVP-Server `gen-val/json-files/ML-DSA-sigVer-FIPS204/internalProjection.json` | `c719d09ba78c58c8a2083f0967c23fafb2e088bc` (upstream sha256 `4854f792…d5fe9173a`) | NIST, public domain | groups 1, 3 and 5 (15 cases each); re-serialised, `sk` dropped |
| `acvp/ML-DSA-sigGen-FIPS204-<set>-pure.json` | same, `ML-DSA-sigGen-FIPS204/internalProjection.json` | same (upstream sha256 `ba88872c…36a6b0d3b6`) | NIST, public domain | groups 1 and 13, 3 and 15, 5 and 17 (30 cases each); re-serialised, `sk` dropped |
| `eip-8355/test-vectors-mldsa<set>.json` | ethereum/EIPs `assets/eip-8355/test-vectors.json` | `bdec619add117cc7d79d21a0d6551216016b4104`, unchanged at `29924da` (upstream sha256 `ca3bdf2c…8fcdff5b`) | CC0-1.0 | the set's 19, 19 and 21 entries, plus the one short-input entry, which upstream prices for ML-DSA-44 |
| `oracle-outcomes-<set>.json` | generated | | | per corpus vector: SHA-256 of the precompile input and the verdict |
| `edge-cases-<set>.json` | generated | | | 23 EVM-level cases: empty message, word boundaries, ±1 byte, bit flips, framing, non-empty context |
| `mldsa65_nist_acvp.json` | core-geth PR #708's fixture | usnistgov/ACVP-Server `975de31eb83d87039ec88934fdc47d8c312b892d` | NIST, public domain | byte-identical; sha256 `15ca8f7c710ce1f986ed13761a4f8f1461b9583829b278b9a80df0e85d6a3b47`; see below |

Most ACVP vectors carry a non-empty context. The precompile fixes the context to empty, so those must be rejected even
when the source marks them valid; `MldsaConformanceSpec` checks that, and checks source labels only on the empty-context,
well-formed vectors (170, 199 and 230).

`scripts/elysium/mldsa-oracle` generates the oracle files with cloudflare/circl v1.6.1. v1.6.3 (go-ethereum) gives
byte-identical output for all three sets. The oracle also checks every well-formed vector against its source label
under the vector's own context, and stops on a mismatch (there are none). To regenerate, from that directory, with the
upstream files named as `prep.py` says:

```
python3 -I prep.py <upstream dir> ../../../src/test/resources/elysium <cases dir>
go build -o /tmp/mldsa-oracle . && cd ../../../src/test/resources/elysium && /tmp/mldsa-oracle <cases dir>
```

`mldsa65_nist_acvp.json` holds two known-answer examples with an empty context: sigGen group 3 case 44 (valid) and
sigVer group 3 case 39 (invalid, "modified message"). The case numbers are those of the revision in the table; the same
number at the later revision used for `acvp/` is another vector.
