# Elysium ML-DSA-65 NIST examples

`mldsa65_nist_acvp.json` is a byte-identical copy of Core-Geth PR #708's fixture.
Source: [NIST ACVP-Server, FIPS 204](https://github.com/usnistgov/ACVP-Server/tree/975de31eb83d87039ec88934fdc47d8c312b892d/gen-val/json-files).
The valid case is sigGen group 3/case 44; the invalid case is sigVer group 3/case 39.
Both use pure ML-DSA-65 with an empty context.
SHA-256: `15ca8f7c710ce1f986ed13761a4f8f1461b9583829b278b9a80df0e85d6a3b47`.
These are two known-answer examples, not the full NIST conformance suite.

## Conformance corpus

Read by `Mldsa65ConformanceSpec` (`src/test/scala/com/chipprbots/ethereum/vm/`). Test resources only; nothing here
ships. Every vector is ML-DSA-65, pure (not HashML-DSA), external interface.

| File | Upstream | Revision | Licence | Notes |
|---|---|---|---|---|
| `wycheproof/mldsa_65_verify_test.json` | C2SP/wycheproof `testvectors_v1/mldsa_65_verify_test.json` | `c0cfeee0654850a5f407628a00381e6e685227cd` | Apache-2.0 | byte-identical, all 210 cases |
| `acvp/ML-DSA-sigVer-FIPS204-65-pure.json` | usnistgov/ACVP-Server `gen-val/json-files/ML-DSA-sigVer-FIPS204/internalProjection.json` | `c719d09ba78c58c8a2083f0967c23fafb2e088bc` (upstream sha256 `4854f792…0d5fe9173a`) | NIST, public domain | group 3 only (15 cases); re-serialised, `sk` dropped |
| `acvp/ML-DSA-sigGen-FIPS204-65-pure.json` | same, `ML-DSA-sigGen-FIPS204/internalProjection.json` | same (upstream sha256 `ba88872c…6a2b0d3b6`) | NIST, public domain | groups 3 and 15 (30 cases); re-serialised, `sk` dropped |
| `eip-8355/test-vectors-mldsa65.json` | ethereum/EIPs `assets/eip-8355/test-vectors.json` | `bdec619add117cc7d79d21a0d6551216016b4104` (upstream sha256 `ca3bdf2c…92c19e352`) | CC0-1.0 | the 19 `mldsa_65` entries plus the short-input entry; `Gas` is EIP-8355's schedule, not fukuii's |
| `oracle-outcomes.json` | generated | — | — | per corpus vector: SHA-256 of the precompile input and the verdict |
| `edge-cases.json` | generated | — | — | 23 EVM-level cases: empty message, word boundaries, ±1 byte, bit flips, framing, non-empty context |

Most ACVP vectors carry a non-empty context. The precompile fixes the context to empty, so those vectors must be
rejected even when the source marks them valid; the spec checks that, and checks source labels only on the 199
empty-context, well-formed vectors.

The generated files come from `scripts/elysium/mldsa65-oracle`, which runs the precompile body of core-geth PR #708 and
go-ethereum PR #36324 (`cloudflare/circl` `mldsa65.Verify` with a nil context, fixed-offset slicing). circl v1.6.1
(core-geth) and v1.6.3 (go-ethereum) give byte-identical output. The oracle also checks each well-formed vector against
its source label under its own context (0 mismatches). To regenerate, from that directory:

```
python3 -I prep.py <dir holding wyche65.json, acvp-sigver.json, acvp-siggen.json>   # upstream files, as above
go run . cases.json
```

The fixture `mldsa65_nist_acvp.json` above records its invalid case with an empty context, but sigVer group 3 case 39
was signed under a 250-byte context; it is rejected for that reason before its modified commitment matters. The corpus
here covers the modified-commitment case properly (Wycheproof).
