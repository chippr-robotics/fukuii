# Post-quantum keys in fukuii's keystore: options

Research note, 2026-12-22. Backlog: B-1121 (closed). fukuii at `staging` c0ce0ae8b. A dated record: the code and the
upstream drafts it describes will move, and this page is not kept in step with them.

**Outcome (maintainer, 2026-12-22):** the keystore is not extended for post-quantum keys while the upstream formats
and parameters are unsettled. See [Decisions taken](#decisions-taken).

Marks: **[read]** = read in source or in the spec by the note's author. **[agent]** = reported by the watchword agent
as read, and not re-checked. **[est]** = an estimate or inference, not a sourced fact.

## Summary

1. Do not put post-quantum keys in the existing keystore or behind `personal_*`. The file format assumes one key is
   one address, and it would load a 32-byte PQ seed as a secp256k1 key without complaint.
2. Nothing upstream is settled enough to adopt. Two drafts for key files both claim `version: 5`; two drafts for
   key derivation give different keys from the same phrase; no wallet or client ships a leanSPHINCS account keystore.
3. A leanSPHINCS key is a 32-byte seed plus an exact parameter set, and it has a signing budget that nobody
   enforces. The count cannot live in the key file.
4. The sensible order: harden today's key files (B-1126), write the key record as a short spec, build a devnet-only
   offline tool, and put any runtime signing behind an external signer.

## fukuii today

- **Format:** Web3 Secret Storage v3, scrypt (n=2^18, r=8, p=1), AES-128-CTR, Keccak MAC
  (`keystore/EncryptedKey.scala:25-43,57`) [agent].
- **One key, one address:** the address is `kec256(pubKey)`, the filename ends with it, and lookup depends on that
  (`KeyStore.scala:145,158-174`) [agent].
- **CLI:** `generate-private-key`, `generate-key-pairs`, `derive-address`, `generate-allocs`, `encrypt-key`
  (`cli/CliCommands.scala`) [agent].
- **RPC:** `personal_*` and `eth_sign*`; `personal` is on by default over IPC only [agent].
- **Frame transactions cannot be signed locally:** the signing path throws (`domain/SignedTransaction.scala:116-117`)
  [agent].
- **A leanSPHINCS signer exists for tests only:**
  `modules/crypto/src/test/.../leansphincs/LeanSphincsReferenceSigner.scala`, which says it "must never be used for a
  real key" [read].

No decision on PQ key storage exists in specs 032–034 or the conformance matrix. Related backlog: B-934 (seed
protection in HSM/KMS, open), B-933 (Web3Signer, open), B-803 (review of the external draft PR #2264, an ML-DSA-65
precompile; blocked).

## What a key is, per scheme

**leanSPHINCS** [agent, from `lean-sphincs` README, `formal/Scheme/Spec.lean` and `evm/sphincs.py` at both pins]

| | `e03316d` (releases) | `27c690a` (hegota-devnet-1) |
|---|---|---|
| Secret | 32-byte seed | 32-byte seed |
| Public key / signature | 36 / 5,646 bytes | 40 / 6,772 bytes |
| Limit, standard / automated | 340,000 / 32,610,000 | 130,687 / 33,981,680 |
| Claim key in a frame transaction | `keccak256(pk)` | the 40-byte key itself |

- **What to store:** the seed, the profile (standard or automated) and the exact parameter set. The profile changes
  the public key; everything else is recomputed.
- **Cost:** generating a standard key is at most about 629,000 Keccak permutations; an automated key about 644
  million. A signature is about 360,000.
- **The limit is a total across every device holding the seed.** At `27c690a`, repeated and failed requests count
  too. Neither the verifier nor the protocol enforces it (EIP-8141 text).
- **Losing the count breaks nothing at once.** Signing is deterministic and has no index to reuse, unlike XMSS or LMS.
  The owner just no longer knows the margin. Upstream's wallet document says: after a restore, the count is unknown,
  so move to the next key.
- **How fast the margin goes** [est, the generic FORS attack, not a proven bound]: at `27c690a` a standard key falls
  from about 2^161 at the limit to 2^141 at ten times it and 2^109 at a hundred times.
- **A seed must not cross parameter sets** [est, from reading `keygen`]: key generation hashes the profile and the
  seed but not the parameter-set name. The two pins differ only because the hash size changed.

**ML-DSA** [agent, from the LAMPS certificate draft and EIP-8051/8355; FIPS 204 itself was not reachable]

- The private key is a 32-byte seed, an expanded key (2,560 / 4,032 / 4,896 bytes) or both. The seed form is
  recommended; a seed cannot be recovered from an expanded key.
- The precompile EIPs fix an empty context string and pure ML-DSA, so a signer must not use HashML-DSA.
- No signing budget.

**Falcon** would need the expanded key stored: BouncyCastle's class has no seed constructor [agent].

## Signers that exist [agent]

- `lean-sphincs`: a Python reference signer, "Under audit… Do not use in production".
- leanVM bindings 0.26.0: a Rust core with a Java package, standard profile only, needs Java 25. No zeroization or
  constant-time claim found.
- go-ethereum `hegota-devnet-1`: `crypto/leansphincs` has `GenerateKey` and `Sign`; only tests call them.
- BouncyCastle 1.87 (already a dependency): `MLDSASigner`, `SLHDSASigner`, `FalconSigner`; seed-only ML-DSA private
  keys are supported. No leanSPHINCS.

## What others have done [agent]

- go-ethereum's keystore, Web3Signer and clef: no post-quantum key type.
- execution-specs for Hegotá devnet-1: test keys are bare seeds.
- EIP-8310 and ERC-8519 (validator XMSS keys) both extend ERC-2335 and both claim `version: 5`, with different
  ciphers. Both keep the signing state out of the key file.
- The lean-sphincs wallet document (SLIP-0010 style, 24 words) and ERC-8499 (SLIP-0021/0027) derive different keys
  from the same phrase.
- EIP-8141 at head adds "keyed accounts": account storage holds `verifier || k || key`, and a set-key operation
  rotates it. A lost key is a lost account.

## Options

Build sizes are judgement.

| | Option | Build | Main problem | Parameter change |
|---|---|---|---|---|
| A | Add a key type to the v3 file | S | A PQ seed can be loaded as a secp256k1 key; no place for the account relation | easily missed |
| B | A new versioned file with a `scheme` block | M | our own schema until a standard settles | exact set recorded, unknown sets refused |
| C | PKCS#8 with standard OIDs | S | no leanSPHINCS OID found; fine for ML-DSA | n/a |
| D | External signer (clef or Web3Signer style) | M, plus the signer | no PQ signer exists yet | handled in the signer |
| E | HSM or cloud KMS | L | vendor support: ML-DSA-65/87 yes, leanSPHINCS not found | vendor firmware |
| F | Derive from a recovery phrase | M | two conflicting drafts; a path is hard to change | needs a label per set |
| G | Offline CLI, no node integration | S–M | user manages the file | rebuild the tool |
| H | Session keys: a cold PQ root authorises device keys | L | needs account code | rotate the device keys |

Option A has a failure worse than a wrong address. If a PQ seed were ever used as an ECDSA key, the signature would
publish a secp256k1 public key for it, and a quantum attacker could recover the seed from that [est].

## The key record

Whatever holds it, the record needs: scheme; exact parameter set and upstream commit; profile; public key; the
encrypted seed; and a list of `(chain id, account, verifier, key)` bindings. A PQ key is not an address, so the
bindings are hints and chain state decides. The signing count stays outside the file, is saved before a signature
is released, and a restored key is treated as "count unknown, rotate".

## The unenforced budget

The cost of rotating is paid now and the risk of not rotating is distant and invisible, so users will defer it. The
account nonce is only a lower bound on use: fee-bump replacements, off-chain signatures and other chains all count.
One signature a minute reaches 130,687 in about 91 days, so a service cannot stay on a standard key. A tool should
refuse at the limit, not warn. The durable answer is option H: a key that seldom signs authorises keys that are
cheap to replace, and rotation stops depending on anyone's bookkeeping.

## Recommendation

1. **Now, independent of post-quantum work:** harden the handling of today's secp256k1 key files and of the key
   commands of `fukuii cli`. Tracked as B-1126.
2. **Write the key record as a short spec, with no code** (option B). Keep it in its own directory. Do not use
   `version: 5` while two drafts claim it.
3. **Then a devnet-only offline tool** (option G): generate, show the public key, sign a frame transaction's hash.
   Refuse public chain ids. Port a signer into main code only with known-answer tests and a differential test.
4. **Runtime signing through an external signer** (option D), joined with B-933 and B-934.

Do not build yet: PQ keys through `personal_*`, phrase import, the automated profile, Falcon keys, HSM integration,
or ML-DSA keys while B-803 is blocked.

## Decisions taken

Maintainer, 2026-12-22:

- **No keystore extension now.** Post-quantum keys do not go into the keystore while so much upstream is unclear.
  fukuii verifies post-quantum signatures and does not hold the keys.
- **Signing and wallets stay out of the execution client for now**, as the trend in the other execution clients has
  it. Web3Signer is the enterprise standard for signing.
- **Harden today's key files** (recommendation 1): B-1126.
- **On-node signing is wanted later.** Once the standards and parameters are settled, signing with a key in the
  node's own keystore fits fukuii's theme of node independence: B-1129, which waits on the key record (B-1125).

## Open questions

1. Is a devnet-only signer acceptable before the lean-sphincs audit ends?
2. The record format, when the time comes: an interim schema of our own, or wait for EIP-8310 and ERC-8519 to settle.
   Raise their version clash upstream?
3. Which derivation draft, if any. The research says wait.
4. At the signing limit: hard refusal, or an override.
5. Raise the parameter-set point about `keygen` with lean-sphincs?

## Not reached

FIPS 204, 205 and 206 directly (NIST hosts are blocked). Signing time on the JVM: only permutation counts are known.
