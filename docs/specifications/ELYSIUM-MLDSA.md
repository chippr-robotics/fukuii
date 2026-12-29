# Elysium: draft ML-DSA verification precompiles

**Status**: Draft. No public network schedules it. It runs on
[elysium-devnet-0](../runbooks/elysium-devnet-0.md), a devnet branch.

Elysium is the proposed Ethereum Classic fork for post-quantum signatures
([issue #2215](https://github.com/chippr-robotics/fukuii/issues/2215)). This part of it verifies ML-DSA (FIPS 204)
signatures for ordinary contract calls, as [EIP-8355](https://eips.ethereum.org/EIPS/eip-8355) defines them (checked
against ethereum/EIPs `29924da`, 2026-12-29, a Draft). GravityLab contributed the ML-DSA-65 precompile and the
activation in [#2264](https://github.com/chippr-robotics/fukuii/pull/2264). Frame transactions and the other proposed
signature schemes are separate.

| Precompile | Address | Public key | Signature | Base gas |
|---|---|---|---|---|
| `VERIFY_MLDSA44` | `0x12` | 1,312 bytes | 2,420 bytes | 6,500 |
| `VERIFY_MLDSA65` | `0x13` | 1,952 bytes | 3,309 bytes | 9,000 |
| `VERIFY_MLDSA87` | `0x14` | 2,592 bytes | 4,627 bytes | 13,500 |

- **Input**: public key, signature, then the message, which is everything that follows and may be empty.
- **Scheme**: pure ML-DSA with the empty context. A signature made under another context is rejected.
- **Output**: always 32 bytes, `1` for a valid signature and `0` for an invalid one or an input too short to hold the
  key and the signature. The call itself never fails, except for lack of gas.
- **Gas**: the base cost plus 6 per 32-byte word of the message, charged before any verification work. A short input
  costs the base.

## Activation

`elysium-block-number = B` in an ETC chain's configuration activates the three together at block `B`; `0` is from
genesis; absent or `null` is off. Elysium does not depend on Wasp or Stinger. The block feeds the fork id, the
pre-warmed address set (EIP-2929) and `eth_config`.

Only block activation is supported. `elysium-timestamp`, an ETH chain, a block above zero together with an ETC timestamp
fork, and a block that the fork id reads as "not scheduled" are all refused when the node starts.

## Other clients

[go-ethereum #36324](https://github.com/ethereum/go-ethereum/pull/36324) implements the same profile, but go-ethereum
does not run ETC.

[core-geth #708](https://github.com/etclabscore/core-geth/pull/708), at `a7156e7`, does not match this profile yet:

- it has ML-DSA-65 only, and charges `250000 + 12` per word where EIP-8355 has `9000 + 6`, so it leaves the chain at the
  first transaction that calls or accesses one of the three addresses with a different cost;
- its BLS12-381 precompiles use the old draft addresses `0x0a` to `0x12`, so `VERIFY_MLDSA44` at `0x12` would collide
  with `MapG2` on a chain that activates both.

Its activation key is `mldsaPrecompileBlock`, and it puts that block in its fork id, as fukuii does.

## Tests

`MldsaConformanceSpec` runs Wycheproof, NIST ACVP and EIP-8355's vectors for each parameter set, plus generated edge
cases, against verdicts recorded from cloudflare/circl. Provenance is in `src/test/resources/elysium/README.md`.

The [LogtreesTreemap example](../examples/logtrees_treemap_mldsa_example.sol) shows a transaction or relayer submitting
an ML-DSA-authorized `logN` action. It is illustrative: keys must be enrolled before the ECDSA key is compromised, and
key management, recovery and the protection of every write path are the application's work.
