# Frame transactions (EIP-8141) — conformance matrix

EIP-8141 frame transactions on ETH, at the Bogotá fork (`bogota-timestamp`, Hegotá's execution layer; spec 032 slice 8).
Every rule is gated on Bogotá. No shipped chain declares `bogota-timestamp` (ETH mainnet, Sepolia, Hoodi, Platåberget,
Ephemery, ETC, Mordor), so none of this is active on any of them. ETC's profile (the Frames fork, T086) is not built
yet.

## The pinned triple

**The re-pin is partly landed.** fukuii was built for bogota-devnet-3, which was skipped. The target is now
hegota-devnet-0 ([spec 033](https://github.com/chippr-robotics/fukuii/blob/staging/specs/033-bogota-devnet-3/spec.md);
its `research.md` holds the triple). Spec 033 T013 (payload with `nonce_keys`, hashes), T014 (no `PROOF_COMMIT_FLAG`, no
P-256 verifier), T015 (leanSPHINCS at lean-sphincs `e03316d`, keyed by `keccak256(pk)`) and T016 (calldata floor
over every frame byte), T017 (the set-delegate operation of the default code) and T018 (EIP-7851) are in the code at
`2a8d5a46`. Rows below say which pin they describe.

| Part | Built at | Target (hegota-devnet-0, read 2026-12-11) |
|------|----------|-------------------------------------------|
| EIP text | ethereum/EIPs @ `2a8d5a46` for T013, T014, T016; the rest was built at PR-12714 (lightclient/EIPs) @ `75fa26cc` | ethereum/EIPs @ `2a8d5a46` |
| Fixtures | `tests-hegota-devnet@v0.1.0` run locally: `for_bogota/bogota/` and `for_amsterdamtobogotaattime15k/` pass 3,963 / 3,963 (2026-12-12, after B-851 and B-854; eip8141 1,856 / 1,856, eip7851 1,063 / 1,063, eip8151 850 / 850, eip8483 138 / 138). The rest of `for_bogota/` (the older forks' tests filled at Bogotá) is recorded in spec 033 `research.md`, with each run. | `tests-hegota-devnet@v0.1.0`, filled from execution-specs @ `58942c65` |
| Devnet | `bogota-devnet-3` (skipped) | `hegota-devnet-0` |
| leanSPHINCS | ethereum/lean-sphincs `formal/Scheme/Spec.lean` @ `e03316dff00781c6e11a9ddaba15d3f6b63a87d5` (T015): 36-byte public key, 5,646-byte signature, claim key `keccak256(pk)`, 21,200 gas; checked against leanVM through `py-lean-pq==0.23.0b3`, the verifier EELS fills with | ethereum/lean-sphincs @ `e03316df`: 36-byte public key, 5,646-byte signature, 21,200 gas |

Nothing in the EIP-8141 subtree of the fixtures is left to change for the target.

At `2a8d5a46`: PROOF frames are mode 3 with flags 0, EIP-7906 ASSERT is mode 4, HASCLAIM is `0xb4`,
`TXPARAM_STATE_GAS_LEFT` is `0x0B`, and the verifiers sit at `0x81a1` (secp256k1) and `0x81a3` (leanSPHINCS); `0x81a2`
is no longer one.

Seams for spec 033, both off on every config (`EvmConfig`): `eip7906Enabled` (mode 4 valid only when on) and
`eip8151Enabled` (ECRECOVER halts in the pure context). The EIP-8250 seam is gone: the payload carries `nonce_keys`,
and any key makes the transaction invalid.

## Matrix

| EIP-8141 section | fukuii | Test / vector | Compared with | Status |
|------------------|--------|---------------|---------------|--------|
| Constants | `domain/FrameTransaction.scala` (`FrameTransactionRules`) | `FrameTransactionSpec` | EIP text | Done |
| Payload encoding, field definitions | `FrameTransactionRules.payload/encode/decode`; wire in `ETHPackets` | `FrameTransactionSpec`: 5 EIP hash vectors @ `2a8d5a46` (`eips-2a8d5a46/tx-hash-vectors.json`) decode and re-encode byte-exactly, wire round trip; non-canonical int, 19-byte address, arity refused, the old six-item payload refused | EIP assets @ `2a8d5a46`; fixtures v0.1.0 decode | Done |
| `nonce_keys` (reserved) | `FrameTransaction.nonceKeys`, 7-item payload `[chain_id, nonce_keys, nonce, sender, frames, fees, blob_versioned_hashes]` | `FrameTransactionSpec`: a non-empty list (a single zero key included) round-trips and is invalid; a non-canonical key and a string in its place refused at decode | EIP text @ `2a8d5a46` | Done |
| Constraints | `FrameTransactionRules.staticViolation` | `FrameTransactionSpec`, `FrameTransactionValidationSpec` (mode 4, >64 frames, value outside SENDER, late PROOF, any flag on a PROOF frame, nonce at 2^64 - 1, a nonce key) | EIP text @ `2a8d5a46`; fixtures v0.1.0 | Done |
| Signature hash | `signingPreimage`, `signatureHash` (each proof elided to `[claim, len(proof)]`) | 5 EIP vectors @ `2a8d5a46`, incl. the mixed vector's preimage; replacing a proof leaves the hash unchanged | EIP assets @ `2a8d5a46` | Done |
| Transaction hash | `proofDigests`, `witnessHash`, `transactionHash`; `SignedTransaction.hash` | 5 EIP vectors @ `2a8d5a46` | EIP assets @ `2a8d5a46` | Done |
| Validity before execution (chain id, nonce, fee budget, block reservation, activation) | `StdSignedTransactionValidator.validateFrameTransaction` | `FrameTransactionValidationSpec` | EIP text | Done |
| Receipt encoding | `domain/Receipt.scala` `FrameTxReceipt`; `ReceiptCodecs`; `ReceiptStorage` | `FrameTxReceiptSpec` (bytes derived by hand from the grammar; the EIP has no receipt vectors) | nothing outside fukuii | **Uncompared**: no outside known answer until the `tests-bogota-devnet` fixtures are cut |
| Networking: eth/69 receipt, eth/68 | `ETHPackets.ReceiptBloomFreeEnc` / `ReceiptBloomEnc` | `FrameTxReceiptSpec` | EIP text | Done; blob sidecar wrapping of type 6 not done (filed, see Blob handling) |
| Protocol verifiers (native evaluation) | `vm/ProtocolVerifiers.scala` | `ProtocolVerifiersSpec`: EIP-155 example (secp256k1); negatives, and boundary signatures built from ECDSA's equation: s = N/2 accepted, s = N/2 + 1 refused, r = 0, s = 0, r = N, r = 2^256 - 1; `0x81a2` is not a verifier. leanSPHINCS (`src/test/resources/eip8141/lean-sphincs-e03316d/`): all 53 distinct `0x81a3` inputs of the fixtures, whole (17 in accepted blocks; negatives: 5,745, 5,747 and 5,710 bytes, key != `keccak256(pk)` (four ways), public key last, zeros before `msg`, nonzero padding, other `msg`, other public key, flipped bytes in every section), each with leanVM's verdict; 144 leanVM-signed random cases (4 keys, 8 signatures, one-byte changes in every field and signature section, another key, another message); 21,200 gas, one short refused; the input rearranged | leanVM (`py-lean-pq==0.23.0b3`), lean-sphincs `evm/sphincs.py` @ `e03316d`, fixtures v0.1.0 | Done @ `2a8d5a46`: secp256k1 (P-256 removed, T014); leanSPHINCS (T015). leanVM differential run once on 4,608 random cases (64 keys, 256 signatures): 4,608 agree |
| leanSPHINCS | `crypto/.../leansphincs/` | `LeanSphincsSpec`, `LeanSphincsDifferentialSpec` (`crypto/src/test/resources/leansphincs/lean-sphincs-e03316d/`): `formal/Tests/Spec.lean`'s vectors and `#guard` negatives, its key-generation intermediates, the 35 `evm/test/LeanSphincs.t.sol` vectors, the 45 scheme inputs of the fixtures, 178 random cases from `evm/sphincs.py`, all reproduced by a test-only signer | lean-sphincs `evm/sphincs.py` @ `e03316d`; leanVM (`py-lean-pq==0.23.0b3`): 264 of 264 verify cases agree, and its `from_seed` / `sign` reproduce Spec.lean's and sphincs.py's keys and signatures byte for byte | Done (T015) |
| Proof frames, pure context, verifier-address halts, delegation to a verifier | `ledger/FrameTxExecutor.scala` (`proof`); `vm/FrameOpCodes.pureForbids`, checked in `OpCode.execute` and `CallOp.execute`; `VM.call` halts a message call to `0x81a1` or `0x81a3` from Bogotá; `VM.resolveCode` resolves a delegation to a verifier to empty code, and a delegation stored at a verifier is not followed for gas or the BAL (`OpCode.followedDelegation`, `BlockPreparator.recordPreExecutionReads`, `ProgramContext`), as EELS `resolve_delegated_code_address` / `calculate_delegation_cost` @ `58942c65` | `FrameTxExecutionSpec`: secp256k1 claim, a claim over another message, a contract verifier (STOP, STATICCALL to identity) and its halts (ADDRESS, SLOAD, STATICCALL to a non-precompile, REVERT), a precompile or codeless target, a direct call to `0x81a1`; a proof frame to `0x81a2` (a codeless contract verifier, refused); a leanSPHINCS proof frame (a fixture input) through the frame loop, charged its whole limit (100 + 21,200), seen by HASCLAIM, and refused one gas short, tampered, or keyed by the public key instead of its hash; a contract verifier's BAL entries | EIP text @ `2a8d5a46`; fixtures v0.1.0 (`verifier_address_state`, `protocol_verifier_calls`: up to the 8483 BAL entries) | Done, except a delegation at a verifier to an `0xef0101` designation (T018) |
| Behavior (frame loop, modes, caller/ORIGIN, entry access charge, value) | `FrameTxExecutor.execute`, reached from `BlockPreparator.executeTransactions` (import and building) and from replays (`executeTransaction`, `StxLedger.simulateTransactionWithTracer`) | `FrameTxExecutionSpec`: self-paying EOA, SENDER before approval, no payer, VERIFY failure, a delegated target (entry + delegation access, both recorded), a value the caller cannot cover (entry access only, the delegation not resolved, also when entry + delegation exceed the limit), a limit that covers the entry but not the delegation (halts), a delegation stored at a protocol verifier's address (not followed, its target not recorded), a value frame to an absent account whose state limit misses the new-account charge (halts), a payer drained to empty by `max_cost` (removed; also after a zero-value frame to it; re-created by a later value frame); a frame that targets a precompile keeps the deletions and created addresses of earlier frames (B-854: a successful frame extends the transaction's warm addresses, warm slots, deletions and created set, `FrameTxExecutor.completed`, as EELS `execute_frame` and `incorporate_frame_outcome` do) | EIP text; execution-specs `forks/bogota` `execute_frame` / `create_evm_from_frame` @ `58942c65`; geth devnet-2 `executeFrame`; fixtures v0.1.0 (`eip8141/warmth`, 273 / 273) | Done |
| Default code | `FrameTxExecutor.run` (VERIFY natively; SENDER/DEFAULT run the empty code; PROOF invalid); the set-delegate operation, `FrameTxExecutor.setDelegate` (SENDER frame, target the codeless sender, data `0xca5eb5e1 ‖ address`) | `FrameTxExecutionSpec` (set-delegate: the write and its cost, malformed data, a zero delegate, a pool short of a charge, a batch unroll, the sender's later ECDSA transaction) | EIP text @ `2a8d5a46`; EELS `execute_default_set_delegate_code` @ `58942c65`, read side by side 2026-12-12 (order, charges on each path, claim, write, journal, receipt); fixtures v0.1.0 (eip7851 1,063 / 1,063) | Done |
| APPROVE (0xaa) | `vm/FrameOpCodes.scala` `APPROVE`, `vm/FrameTx.scala` `FrameApproval` (shared with the default code) | `FrameTxExecutionSpec`: smart account APPROVE(3), a scope outside the flags | EIP text | Done |
| TXPARAM, FRAMEDATALOAD, FRAMEDATACOPY, FRAMEPARAM, HASCLAIM (0xb0–0xb4) | `vm/FrameOpCodes.scala`, Bogotá table `EvmConfig.BogotaOpCodes` | `FrameTxExecutionSpec` (TXPARAM 0x02/0x0A, HASCLAIM, FRAMEPARAM status; FRAMEDATALOAD and FRAMEDATACOPY of a frame's data, their halts on a proof frame's data (a zero-length copy included) and past the last frame; halt outside a frame transaction); `EvmConfigTimestampForkSpec` (table) | EIP text | Done; no fixture yet |
| Gas accounting: per-frame pools, state-gas attribution and refills, settlement, block 2D accounting | the reservoir is `state_gas_left`, a shortfall halts (`ProgramState.cannotFundStateGas`, code deposit in `VM.saveNewContract`); `FrameJournal` holds SSTORE owners and cross-frame refills; settlement in `FrameTxExecutor.settle` | `FrameTxExecutionSpec`: exact settlement and balances, the state pool halting a new slot, a refill lowering an earlier frame's receipt, a CREATE paying the new account and the code deposit from the frame's state pool (one short: the CREATE fails, no state gas attributed). Calldata floor @ `2a8d5a46`: `FrameTransactionRules.calldataFloorGas` = 12,000 + 64 × the RLP length of every frame with its full data, proofs included (EELS `calculate_frame_transaction_intrinsic_cost` @ `58942c65`) | EIP text; fixtures v0.1.0 (no gas-used failure left, of 376 before T016) | Done. A transaction sent with value to a protocol verifier halts as any frame does: its EIP-2780 new-account charge is restored to the baseline, so drawn from gas_left it is forfeited as execution gas (B-851, `VM.call`; EELS `process_call` `restore_state_gas` then `forfeit_remaining_gas`; `transaction_to_verifier`, 10 tests, and a `FrameTxExecutionSpec` case) |
| Atomic batches | `FrameTxExecutor` (snapshot at batch start, unroll, skip) | `FrameTxExecutionSpec` | EIP text | Done |
| Blob handling | blob fee inside `max_cost` and settlement (`FrameTxExecutor`); BLOBHASH reads the frame transaction's hashes, halts in a proof frame; every count of a block's blobs reads `Transaction.blobVersionedHashes` (type 3 and type 6): the body's `blobGasUsed` (`StdBlockValidator`), newPayload's versioned hashes and blob gas, the built header (`EngineApiService`), the proposer's blob count; EIP-7594's six blobs per transaction (`validateFrameTransaction`); `effectiveGasPrice` takes the block's blob base fee (`BlobGasUtils.blobBaseFeeOf`) in the receipt, the mined transaction object, GraphQL `gasPrice`/`effectiveGasPrice`, `eth_feeHistory` rewards and the gas price oracle; a pending transaction reports its fee cap (`max_fee / max_gas`), as every type does | `StdBlockValidatorBlobGasSpec` (frame blobs alone, beside a type 3, none), `FrameTransactionValidationSpec` (6 / 7 blobs, GASPRICE with a blob base fee), `FrameTxExecutionSpec` (BLOBHASH, blob fee burned), `TransactionResponseGasPriceSpec` (mined price and oracle tip with the block's blob base fee) | EIP text | Consensus accounting done; type-6 blob sidecars on the wire and in `getPayload`'s blobs bundle not done (filed separately; the pool refuses type 6) |
| Expiry verifier frame | static rules in `staticViolation` (`isExpiryVerifierFrame`: a VERIFY frame whose own `target` is `EXPIRY_VERIFIER`; flags, value, state limit 0, data 8 bytes, at most one); at runtime the deployed contract runs like any other VERIFY target (no native shortcut), and before it is deployed the default code reverts (scope 0), so the transaction is invalid | `FrameTransactionSpec` ("an expiry verifier frame": each rule, two frames, a DEFAULT frame to the address, a null target) | EIP text; go-ethereum bogota-devnet-2 `FrameTxValidateStatic` (same rules, same `IsExpiryVerifier` reading) | Static part done (corrected 2026-12-06: before this the rules were not implemented); runtime untested |
| Mempool (EIP-8141 @ `2a8d5a46` "Mempool"; spec 033 T007) | `FramePoolAdmission` (static, prefix shapes and caps, claims before state, direct evaluation), `TxAdmission.validateLocal` / `framePoolRejection`, `PendingTransactionsManager` (one per sender, (sender, nonce) replacement, `revalidateFrameTxs`, gossip P4); P5: `ledger.FramePrefixSimulator` runs a prefix that runs code through `FrameTxExecutor.executePrefix` (import's frame loop, stopped after the prefix) with `vm.ValidationPrefixTracer` (banned opcodes, `SETSELFDELEGATE` via `SelfDelegateOpCode.bannedInValidationPrefix`, sender-only SLOAD, no writes, no empty or `0xef0100`/`0xef0101` nested target, approvals), and records its dependency set; P6: deploy frames (a zero-value CREATE/CREATE2 of `tx.sender` and SSTORE to the sender in the deploy frame only; the sender must end with code), paymasters (`FramePoolAdmission.payerRejection`: every payer's pending `max_fee` within its balance, a paymaster with code under the cap of 1, an empty-code sponsor the reservation alone; `PendingTransactionsManager.framePayerUses` released on every way out of the pool), the eviction order (`FramePoolAdmission.evictionOrder`; per payer at each head, `payerOverflow`; the frame capacity, `frameCapacityVictims`, 1,024 slots of 32 KiB) and the bound on unpaid builds (`EngineApiService.reportUnpaidFrame` tells `FrameBuildUnpaid`, `reportPaidFrames` tells `FrameBuildPaid`; evicted at 3 consecutive unpaid builds on distinct parents); B-871: a peer's frame tx meets everything that verifies no signature on the pool actor, uncharged and in go-ethereum's order (direct evaluation and the pool's rules as a dry run included), then has its claims verified off the actor (`transactions/FrameEvaluation.scala`: `FrameClaimEvaluator`, the bounded `FrameEvaluationQueue`, one job per sender per peer); a claim that does not hold is the one charge, to the peer by node id, in `FrameDebt` (decaying, LRU, a node-wide share); above the ceiling its frame txs are withheld (not fetched, not verified, left undelivered), never disconnected; numbers in `txPool.frame-evaluation`, all policy; P7 (EIP-8151 @ `78597b80` "Public Mempool"): `ValidationPrefixTracer.ecRecoverCalls` and `FramePrefixSimulator` record each address a prefix's ECRECOVER recovers (not `tx.sender`) with its code class (permitted: empty or `0xef0100`; rejected: anything else, `0xef0101` included), revalidating only when a class changes, either way; `FrameSignerLimit` caps pending txs per recovered address in a signature-hash share and a smaller other-digest share, and the same for `pay` frames per paymaster (`Rejection.FrameSignerCap`, `txPool.frame-signers` 16 / 4, fukuii policy pending the owner; `frameSignerUses` released on every way out) | `FramePoolAdmissionSpec`, `FramePoolDirectEvaluationSpec`, `FramePrefixSimulatorSpec` (one vector per trace rule; deploy and paymaster vectors), `FramePoolSimulationSpec`, `FramePoolPaymasterSpec` (reservation across admit, the cap, replacement with a payer change, inclusion and reorganisation, eviction order, unpaid builds), `EngineApiFrameLenientBuildSpec` (the build reports the unpaid and the paid frame txs), `FrameDebtSpec` and `FramePoolPeerDebtSpec` (B-871: charge, decay, ceiling, LRU, node share, queue bounds, one job per sender per peer (another peer's bogus tx for a sender does not turn the real one away), the disconnect purge; each refusal before the claims uncharged, a claim failure and a verifier crash charged, a refusal at the verdict not; verification off the actor, a fatal error releasing its slot, a stack overflow remembered uncharged, a ticker that throws, the executor's lifecycle, stale verdicts, withholding and recovery, the per-message cap, counted after known hashes; 256 txs of 32 replayed claims); `FramePoolSignerSpec` and the signer vectors of `FramePrefixSimulatorSpec` (P7: each call opcode and a relay contract, the classes either way, the cap and its release when mined, evicted, replaced or expired, a reorganisation, the two shares, displacement, per paymaster, the simulation count pinned at heads; after review: a prefix frame aimed at `0x01`, a head's overflow and its equal-rank tie, an all-or-nothing admission, signer and capacity victims in one admission, a set admitted at an older RPC head, a relayed pay-frame recovery, deploy-frame recoveries, short and long ECRECOVER inputs, the vouch path, no set left by a refused tx); `EngineApiFramePoolBuildSpec` corpus v0.1.0: 146 built to the fixture hash, 9,381 refused by policy, 439 rejected-block txs refused, 0 wrong (unchanged by P6: no deploy- or pay-shaped prefix of the release is within the caps) | go-ethereum `hegota-devnet-0` @ `94a7e8fa` framepool (`prefix.go`, `admission.go` incl. `checkPayer` and `capacityVictims`, `simulate.go`, `reset.go`, `evictheap.go`, `config.go`) and `eth/fetcher/tx_fetcher.go` (the debt, B-871), read side by side; no client publishes pool vectors | P1-P6 built (P5 and P6 under review). Per-peer debt built (B-871, reviewed by herald and beacon, revised; its numbers accepted by the owner for now). EIP-8151 signer dependencies and limit built (P7; go-ethereum has no such limit, so its numbers are fukuii's, pending the owner). A peer's prefix that runs code, deploys or names a paymaster is refused until B-858 lands; the canonical paymaster P9 (and with it EIP-8151's canonical paymaster signer), blob frames P8. ETC: type 6 refused (Frames profile, T086) |
| JSON-RPC | type 6 transaction objects carry `from` (the sender), `maxFee`, `nonceKeys` (always present; `[]` on every valid transaction), `frames` (`mode`, `flags`, `target`, `executionGas`, `stateGas`, `value`, `data`; no v/r/s); receipts carry `payer`, `frameReceipts` (`status`, `gasUsed`, `executionGasUsed`, `stateGasUsed`, `logs`) and, with blob hashes, `blobGasUsed`/`blobGasPrice`; single status 1 only if every frame succeeded (decided below); GraphQL r/s/v read 0 | `FrameTxRpcJsonSpec` | execution-apis PR-907 at 8e187368 (`Transaction8141`, `Frame`, `FrameReceipt`); `maxFeePerGas` also carries `maxFee`, as go-ethereum PR #35810's RPC input names it | Partial: tracers do not see inside frames (B-733) |

## Decisions

- **Single receipt status** (replaced 2026-12-12). The `ReceiptPayload` has no transaction-level status and the EIP
  leaves a single status to each interface. fukuii's is 1 only if every frame's status is 1, else 0: a failed frame and
  a skipped frame (status 2) both make it 0, and an empty frame list reads 1. The owner's rule of 2026-12-06 (1 for
  every included transaction) was replaced on 2026-12-12 after the reference was read: go-ethereum hegota-devnet-0 @
  94a7e8fa `core/types/receipt.go` `FrameTxStatus`, and the execution-apis PR-907 @ 8e187368 receipt schema (`status`:
  "derived as 1 if every entry of frameReceipts has status 1, otherwise 0"). `eth_getTransactionReceipt`,
  `eth_getBlockReceipts`, the GraphQL `status` and the console receipt view all read the one derivation
  (`FrameTxReceipt.postTransactionStateHash`); `frameReceipts` is unchanged and nothing encoded changes.
- **GraphQL `r`/`s`/`v`** (user, 2026-12-06). They stay non-null and read 0 for a frame transaction, which has no
  transaction signature; the schema is unchanged.

## Readings of the EIP text that a fixture must confirm

- No reference client or EELS commit at the pin was diffed for this slice: the fixtures for the pin are not cut. The EIP
  text is the authority until `tests-bogota-devnet@v3.0.0` exists.
- go-ethereum compared (2026-12-06): PR #35666's head (`refs/pull/35666/head`) and the `bogota-devnet-2` branch, read
  through raw.githubusercontent.com. Both still implement the devnet-2 design (a signature list, no PROOF frames), so
  they are not the pin; the devnet-3 branch was not reachable. Where the frame loop did not change between the designs
  (`core/state_transition.go` `executeFrame`, `core/vm/evm.go` `Call`/`StaticCall`, `core/vm/instructions_frame.go`
  `FrameApprove`) the comparison is recorded under each reading below as "geth devnet-2".
- Frame entry to an EIP-7702 delegated account also charges the delegation target's warm/cold access from the frame's
  `limits.execution` ("the usual delegation access charges ... still apply"). The EIP does not order it against the
  other entry steps; fukuii follows execution-specs `forks/bogota` (user decision, 2026-12-06), whose
  `execute_frame` and `create_evm_from_frame` run: the entry access; the VERIFY default code for a codeless target that
  is neither a precompile nor a protocol verifier; the caller's balance for a non-zero value (a shortfall reverts,
  consuming the entry access only); the new-account state charge; then `resolve_delegated_code_address`, which charges
  the delegation access (a shortfall halts, consuming the whole limit) and loads the delegated account, so the
  delegation target reaches the BAL only once its charge is paid; then dispatch. `devnets/bogota/2` and geth devnet-2
  `executeFrame` have the same order. A delegation designation at a protocol verifier's address is not followed
  (`resolve_delegated_code_address`); the frame halts at the verifier. A delegated account has code, so it is never
  dead, and the new-account charge never applies to it.
- Ether moves only when a frame's value is not zero (user decision, 2026-12-06, following execution-specs and geth;
  the EIP is silent). execution-specs `process_message` transfers only when `value != 0`, so a zero-value frame makes
  no state modification; geth devnet-2 skips a top-level frame's zero-value transfer "so that the entry point is not
  touched". So a zero-value DEFAULT or SENDER frame neither debits its caller (ENTRY_POINT need not exist) nor touches
  its target, and an existing empty target survives it. Before 2026-12-06 fukuii touched the target, deleting an empty
  one under EIP-161.
- execution-specs removes an account that a state modification leaves empty, and only such an account:
  `state_tracker.modify_state` (`forks/bogota` @ 95094cfed21c) destroys an account that exists with nonce 0, empty code
  and balance 0 after the modification. Every balance or nonce change goes through it (`set_account_balance`,
  `move_ether`, `create_ether`, `increment_nonce`). It does not remove an account that is merely touched: it has no
  touched-account set. An earlier version of this row said execution-specs keeps a drained payer; that was wrong.
- A drained payer is removed (corrected 2026-12-06). A payer other than the sender, with no code and nonce 0, can be
  drained to 0 by the `max_cost` collection. execution-specs `attempt_approval` collects with `set_account_balance`,
  so `modify_state` destroys the payer there, and the settlement refund (`create_ether`, fork.py) re-creates it only
  when the refund is not zero. geth devnet-2 also removes it: the `max_cost` `SubBalance` journals the payer as
  mutated, and `finaliseAmsterdam` removes a mutated empty account. fukuii now matches both: `FrameApproval.approve`
  marks a payer the collection leaves empty for the EIP-161 removal at the end of the transaction, and the settlement
  pays the refund with a touch (`create_ether`). Before 2026-12-06 neither touched the payer, and an empty account
  stayed in the state.
  - fukuii removes the payer at the end of the transaction; execution-specs destroys it when the collection runs. The
    two agree on everything a later frame can observe, because every in-transaction rule reads an empty account and
    an absent one alike: `isAccountDead` decides BALANCE, EXTCODESIZE, EXTCODEHASH (0 for both), CALL's new-account
    charge, the EIP-8037 new-account state charge of a value frame and of APPROVE, and SELFDESTRUCT's beneficiary
    charge. A later value frame to the payer re-creates it in both, nonce 0 holding the value, and pays the new-account
    state charge in both. A zero-value frame to it moves nothing and leaves it for removal. A frame revert or a batch
    unroll that undoes the collection undoes the touch with the world, as it undoes the destruction in execution-specs.
    The EIP-7928 list compares an absent and an empty account alike (`BlockAccessListBuilder.addAccountChanges`).
  - One difference cannot be reached: `destroy_account` also clears storage, so a payer holding storage with nonce 0 and
    no code, drained and then re-funded in the same transaction, keeps its storage in fukuii only. A later CREATE2 to
    its address in the same transaction succeeds in both (since B-723 fukuii no longer applies EIP-7610's storage
    condition), and the new contract starts with an empty storage in both (`initialiseAccount` replaces the trie, as
    `destroy_storage` does in execution-specs). Such an account approves only through the VERIFY default code, which
    needs a secp256k1 key for its address. The only accounts on mainnet with storage, nonce 0 and no code are the ones
    EIP-7610 lists, and no key is known for any of them.
  - Tested in `FrameTxExecutionSpec`: removed with no later frame, removed after a zero-value frame to it, and re-created
    with the value (and the state charge) by a later value frame.
- **Open reading: the VERIFY frame's touch** (B-747, to be settled by the `tests-bogota-devnet` fixtures). fukuii
  touches a VERIFY frame's target, as geth's `StaticCall` does with its zero `AddBalance` (review nit, 2026-12-06;
  kept for `stRevertTest/RevertPrecompiledTouchExactOOG`), so an empty target is removed under EIP-161. execution-specs
  makes no state modification there and never removes a merely touched account, so it keeps it. A VERIFY frame that
  reaches the EVM targets code or a precompile, so the difference can only matter for an empty precompile account.
  fukuii keeps the touch until the fixtures decide.
- "Does not exist under the existence rule of EIP-8037", for APPROVE's sender-account charge and the value frame's
  account charge, is read as EIP-161 dead (absent or empty), as fukuii's CALL account-creation charge reads it. geth
  devnet-2 agrees: `statedb.Empty` in both `executeFrame` and `FrameApprove`.
- EIP-7928 recording in a frame transaction: the sender, each frame's resolved target once its entry charge is paid,
  its EIP-7702 delegation target once the delegation charge is paid, a contract verifier and the precompiles it calls
  (the pure context halts every other access before it is recorded), the coinbase, and every access the EVM records
  itself; a native verifier is not recorded. Tested in `FrameTxExecutionSpec` (2026-12-06: before, a contract
  verifier ran with no recorder and a delegation target was not recorded). geth devnet-2 records the resolved target
  after its entry charge and the delegation target after its charge (`GetCode`), the same accesses in the same
  order.
- Mode 4 (EIP-7906) never reaches the loop while `eip7906Enabled` is off (the validator refuses it); the loop throws if
  it does.
