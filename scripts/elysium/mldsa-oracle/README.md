# ML-DSA precompile oracle

Generates the vectors and expected answers under `src/test/resources/elysium/` for ML-DSA-44, 65 and 87. `main.go`'s
`run` is the precompile body of go-ethereum PR #36324 (`cloudflare/circl`, nil context, fixed-offset slicing); core-geth
PR #708 has the same body for ML-DSA-65. `prep.py` extracts the resources from the upstream files and flattens them into
the oracle's input. Provenance and the commands are in `src/test/resources/elysium/README.md`.
