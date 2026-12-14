# Elysium: draft ML-DSA-65 precompile

**Status**: Draft. No public activation is scheduled.

This ports the standalone ML-DSA-65 component of Elysium from
[Core-Geth #708](https://github.com/etclabscore/core-geth/pull/708), following
[issue #2215](https://github.com/chippr-robotics/fukuii/issues/2215).
Frame transactions and the other proposed signature schemes remain separate.

- Address: `0x0013` (the issue's `0x0101` reference is outdated).
- Profile: pure ML-DSA-65 with an empty context.
- Input: 1,952-byte public key, 3,309-byte signature, then the complete message; empty messages are allowed.
- Output: exactly 32 bytes encoding `1` for valid signatures or `0` for invalid/malformed input.
- Provisional gas: `250000 + 12 * ceil(messageLength / 32)`; short input costs the base amount.
- Fixed input offsets and a fresh Bouncy Castle verifier per call preserve the Core-Geth behavior.

The [LogtreesTreemap example](../examples/logtrees_treemap_mldsa_example.sol) shows an ordinary transaction
or relayer submitting an ML-DSA-authorized `logN` action. It is illustrative; enrollment must precede ECDSA
compromise, and production key management, recovery and protection of every mutation path remain application work.

An isolated ETC development chain can set `elysium-block-number = B` in its chain configuration.
Absent/null disables it; zero activates from genesis. Elysium is independent of Fork 1, Fork 2 and frames.
All shipped public-network settings remain unset. ETH activation is rejected.

This initial port supports block activation only. It rejects `elysium-timestamp`, ambiguous mixed timestamp
schedules, and block values that cannot be represented correctly in the existing fork-ID machinery.
The schedule feeds fork IDs, precompile warmness and RPC discovery.

The proposed `dev/elysium` branch is absent upstream, so this draft starts from current `main` and its
Fork 1/Fork 2 implementation. It can be retargeted when an Elysium integration branch is available.
The final address/gas profile, fuller conformance suite and public activation remain review milestones;
this draft does not claim final EIP-8355 conformance.
