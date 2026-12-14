# Elysium ML-DSA-65 NIST examples

`mldsa65_nist_acvp.json` is a byte-identical copy of Core-Geth PR #708's fixture.
Source: [NIST ACVP-Server, FIPS 204](https://github.com/usnistgov/ACVP-Server/tree/975de31eb83d87039ec88934fdc47d8c312b892d/gen-val/json-files).
The valid case is sigGen group 3/case 44; the invalid case is sigVer group 3/case 39.
Both use pure ML-DSA-65 with an empty context.
SHA-256: `15ca8f7c710ce1f986ed13761a4f8f1461b9583829b278b9a80df0e85d6a3b47`.
These are two known-answer examples, not the full NIST conformance suite.
