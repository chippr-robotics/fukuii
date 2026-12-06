# Frame transactions (EIP-8141) — conformance matrix

EIP-8141 frame transactions on ETH, at the Bogotá fork (`bogota-timestamp`, Hegotá's execution layer; spec 032 slice 8).
Every rule is gated on Bogotá. No shipped chain declares `bogota-timestamp` (ETH mainnet, Sepolia, Hoodi, Platåberget,
Ephemery, ETC, Mordor), so none of this is active on any of them. ETC's profile (the Frames fork, T086) is not built
yet.

## The pinned triple

| Part | Pin | Status |
|------|-----|--------|
| EIP text | ethereum/EIPs PR-12714 (lightclient/EIPs) @ `75fa26cc` | Pinned. The copy fukuii was built from is identical to lightclient/EIPs@75fa26cc. |
| Fixtures | `tests-bogota-devnet@v3.0.0` | **Not cut yet** (devnet note, 2026-12-06). Fixture gate is spec 033's. |
| Devnet | `bogota-devnet-3` | Launch target 2026-12-07. |
| leanSPHINCS | ethereum/EthLib `Cryptography/Sphincs` @ `f0e41b61ed6349f7ae35e8a4528c7da847bf27a8` | Pinned. Parameters freeze 2026-12-08; a re-pin edits `LeanSphincsParams` and its vectors only. |

At this pin: PROOF frames are mode 3, EIP-7906 ASSERT is mode 4, HASCLAIM is `0xb4`, `TXPARAM_STATE_GAS_LEFT` is `0x0B`,
and the verifiers sit at `0x81a1` (secp256k1), `0x81a2` (P-256) and `0x81a3` (leanSPHINCS).

Seams for spec 033, all off on every config (`EvmConfig`): `eip7906Enabled` (mode 4 valid only when on),
`eip8151Enabled` (ECRECOVER halts in the pure context), `eip8250Enabled` (the keyed nonce form, which the codec
already reads byte-exactly, is invalid while off).

## Matrix

| EIP-8141 section | fukuii | Test / vector | Compared with | Status |
|------------------|--------|---------------|---------------|--------|
| Constants | `domain/FrameTransaction.scala` (`FrameTransactionRules`) | `FrameTransactionSpec` | EIP text | Done |
| Payload encoding, field definitions | `FrameTransactionRules.payload/encode/decode`; wire in `ETHPackets` | `FrameTransactionSpec`: 5 EIP hash vectors decode and re-encode byte-exactly, wire round trip; non-canonical int, 19-byte address, arity refused | EIP assets | Done |
| EIP-8250 nonce seam | `FrameNonce.Keyed`, 7-item payload | `FrameTransactionSpec`: keyed round trip, invalid while 8250 off | EIP-8250 @ 75fa26cc | Seam only |
| Constraints | `FrameTransactionRules.staticViolation` | `FrameTransactionSpec`, `FrameTransactionValidationSpec` (mode 4, >64 frames, value outside SENDER, late PROOF) | EIP text | Done; no fixture yet |
| Signature hash | `signingPreimage`, `signatureHash` | 5 EIP vectors, incl. the mixed vector's preimage | EIP assets | Done |
| Transaction hash | `proofDigests`, `witnessHash`, `transactionHash`; `SignedTransaction.hash` | 5 EIP vectors | EIP assets | Done |
| Validity before execution (chain id, nonce, fee budget, block reservation, activation) | `StdSignedTransactionValidator.validateFrameTransaction` | `FrameTransactionValidationSpec` | EIP text | Done |
| Receipt encoding | `domain/Receipt.scala` `FrameTxReceipt`; `ReceiptCodecs`; `ReceiptStorage` | `FrameTxReceiptSpec` (bytes derived by hand from the grammar; the EIP has no receipt vectors) | EIP text | Done; no reference vector |
| Networking: eth/69 receipt, eth/68 | `ETHPackets.ReceiptBloomFreeEnc` / `ReceiptBloomEnc` | `FrameTxReceiptSpec` | EIP text | Done; blob sidecar wrapping of type 6 not done |
| Protocol verifiers (native evaluation) | `vm/ProtocolVerifiers.scala` | `ProtocolVerifiersSpec`: EIP-155 example (secp256k1), go-ethereum P256VERIFY vectors @ 91bc0a9 in low-s form, EthLib leanSPHINCS known answer; negatives | geth vectors, EthLib | Done (library) |
| leanSPHINCS | `crypto/.../leansphincs/` | `LeanSphincsSpec`: all 26 EthLib verify vectors, key_gen and sign known answers (test-only signer), bit-flip negatives | EthLib f0e41b61, leanVM fa4b4393 | Done |
| Proof frames, pure context, verifier-address halts, delegation to a verifier | not built | none | — | **Open (T084a part 2)** |
| Behavior (frame loop, modes, caller/ORIGIN, entry access charge, value) | not built | none | — | **Open (T084)** |
| Default code | not built | none | — | **Open (T083)** |
| APPROVE (0xaa) | not built | none | — | **Open (T083)** |
| TXPARAM, FRAMEDATALOAD, FRAMEDATACOPY, FRAMEPARAM, HASCLAIM (0xb0–0xb4) | not built | none | — | **Open (T083)** |
| Gas accounting: per-frame pools, state-gas attribution and refills, settlement, block 2D accounting | formulas in `FrameTransactionRules` (intrinsic, floor, max_gas, max_cost, GASPRICE); runtime not built | formulas exercised through the validator | — | **Open (T084)** |
| Atomic batches | not built | none | — | **Open (T084)** |
| Blob handling | `blobGas`, `requiredMaxFee`; header blob accounting not wired | none | — | **Open** |
| Expiry verifier frame | static rules in `staticViolation` | none | — | Static part only |
| Mempool | pool refuses type 6 at every fork (`TxAdmission.typeRejection`) | — | — | **Deferred (T088)** |
| JSON-RPC | type 6, chain id, `max_fee`; derived status | none | — | Partial: no `payer`/frame receipts or frames in JSON |

## Where the EIP text and others may disagree

- The receipt's single status is derived by fukuii (success only if every frame succeeded). The EIP leaves this to each
  interface; go-ethereum's choice was not checked.
- No reference client or EELS commit was diffed for this slice: the fixtures for the pin are not cut. The EIP text is
  the authority until `tests-bogota-devnet@v3.0.0` exists.
