# ML-DSA-65 precompile oracle

Generates `src/test/resources/elysium/oracle-outcomes.json` and `edge-cases.json`. `main.go`'s `run` is the precompile
body of core-geth PR #708 (`core/vm/precompile_mldsa65.go`), which go-ethereum PR #36324 shares for parameter set 65.
`prep.py` flattens the upstream Wycheproof and ACVP files into `cases.json`. Provenance and the regeneration command are
in `src/test/resources/elysium/README.md`.
