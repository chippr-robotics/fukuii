# P256VERIFY vectors for the EIP-8141 P256_VERIFIER

- File: `p256Verify.json`, verbatim copy of go-ethereum `core/vm/testdata/precompiles/p256Verify.json`
- Source: ethereum/go-ethereum master at 91bc0a9482cbab7c2f05696eb73dd4b9a0fea5b1
- sha256: 72be71957c3e4292d874b3e2a6a2fc2142524433b01cb9a9552b9bb2528c214d
- Use: each `Input` is `hash || r || s || qx || qy` (EIP-7951). `ProtocolVerifiersSpec` builds the verifier's input
  `key || msg || r || s' || qx || qy` from it, with `key = keccak256(qx || qy)[12:]` and `s'` the low-s form EIP-8141
  requires, and checks the high-s form is refused.
