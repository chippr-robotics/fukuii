# Research: spec 033 — hegota-devnet-0 target and pins

This file is the target triple FR-016 asks for, and the record of what was checked against it. A pin moves in one
reviewed change, with the date the source was read.

## Target triple

| Part | Value | Read |
| --- | --- | --- |
| Devnet | `hegota-devnet-0` (https://notes.ethereum.org/@ethpandaops/hegota-devnet-0) | 2026-12-11, about 22:45 UTC |
| Fixture release | `tests-hegota-devnet@v0.1.0` (ethereum/execution-specs), asset `fixtures_hegota-devnet.tar.gz`, 1,863,606,261 bytes, sha256 `481361a8c4e6accde005a3bf47bd14576a31c9dc331aa5d7bc9533c41a6e1f39` | downloaded 2026-12-11 |
| EELS commit | `58942c65b3f1e13b4fc513d5a0b0ab22455ae252`, branch `devnets/hegota/0` (the fixtures' `_info.url` names it) | 2026-12-11 |

The note still listed the launch target as Friday 2026-12-11. It gave no genesis time, chain id, bootnodes or config
repository. It listed EL images for geth, besu, nethermind, reth, erigon, ethrex and nimbus-eth1, and none as passing
`v0.1.0`.

## EIP pins

| EIP | Pin (ethereum/EIPs) | Notes |
| --- | --- | --- |
| 8141 | `2a8d5a46622e01fe04eb602965c33fdd1cc6d57f` | Re-pinned by the note on 2026-12-11 after EIPs PR-12912; the note's earlier pins were `d44d2fd4` and `4ac9c0fd`. fukuii was built at `75fa26cc`. |
| 7851 | `3e077bf4a72708a04cf0afeb98eabf66eeabe190` | `SETSELFDELEGATE` at `0xA7`, provisional until ACDE #251 (2026-12-17). |
| 8151 | `78597b809ff30dec636687e60885710b3d227972` | With vouching (EIPs PR-12862) and the pure-context `STATICCALL` halt (EELS#4140). |
| 8483 | `03b1c726` | EL half only. The contract addresses are provisional (`TBD` in the EIP). |
| 8015, 8365 | `0ebff04b`, `718595d7` | Consensus layer only. |

Other pins the EIPs name:

- leanSPHINCS: `ethereum/lean-sphincs` at `e03316dff00781c6e11a9ddaba15d3f6b63a87d5`, `formal/Scheme/Spec.lean`. This
  replaces `ethereum/EthLib` at `f0e41b61`, which the old pin used.
- consensus-specs `v1.7.0-beta.6` (`dbc6c68e`), for the paired CL.
- Genesis: `ethereum-genesis-generator` `v6.2.13`. It deploys the EIP-8483 contracts whenever Heze (EL `bogota`) is
  scheduled, at the provisional addresses below, each with balance 0, nonce 1 and storage slot 0 set to `2**256 - 2`.

| EIP-8483 contract | Provisional address | Request type |
| --- | --- | --- |
| Validator PQ registration | `0x0000A087e18201ADFAb5f03b33Cb571F7E158344` | `0x05` |
| Builder PQ registration | `0x00001d225e8c1148b8f9C412a514727f9808ee20` | `0x06` |

An open generator change (ethereum-genesis-generator#358) would move them to
`0x0000ec2ea08D4914025D922623cf84cb70008483` and `0x0000eBafD56733A5b2788C2d394e92E9A00b8483`. That is why FR-019 makes
them chain configuration.

## What the fixture release holds

Blockchain tests, by directory under `fixtures/blockchain_tests/` (files; one file holds many tests):

| Directory | Files |
| --- | --- |
| `for_bogota/bogota/eip8141_frame_transactions` | 228 |
| `for_bogota/bogota/eip7851_code_controlled_delegation` | 105 |
| `for_bogota/bogota/eip8151_account_code_restricted_ecrecover` | 45 |
| `for_bogota/bogota/eip8483_pq_material_registration` | 16 |
| `for_bogota` in all (earlier forks' tests refilled for Bogotá included) | 3,499 |
| `for_amsterdamtobogotaattime15k` | 12 |

The release also holds `blockchain_tests_engine`, `blockchain_tests_engine_x` and `blockchain_tests_engine_reorg`,
and the same tests for the earlier forks. The fixture network names are `Bogota` and `AmsterdamToBogotaAtTime15k`;
the BPO variants on top of Bogotá (`BogotaBPOIncrease` and others) are not modelled by fukuii's replay yet.

## Corrections to the 2026-12-10 gap check

The gap check the retarget started from was made a day before the note's last re-pin. Three things differ:

1. **EIP-8141 is pinned at `2a8d5a46`, not `4ac9c0fd`.** The later commit replaces the leanSPHINCS parameter set
   (36-byte public key, 5,646-byte signature, 21,200 gas, claim key `keccak256(pk)`) and removes the P-256 verifier.
2. **The fixture release exists.** `tests-hegota-devnet@v0.1.0` was published on 2026-12-11. The Hive run against it
   had not happened.
3. **EIP-8483 has an execution-layer half.** EELS adds two checked system calls and two request types to block
   processing, and the release has 16 fixture files for them. A paired CL cannot do this for fukuii.

A fourth point is about fukuii, not the note: **EIP-8151 is not built.** The `eip8151Enabled` flag only halts a
pure-context `STATICCALL` to `ecRecover` inside a `PROOF` frame. The precompile's code check, its gas, the warming,
the block-access-list read and vouching do not exist.

## EIP-8141: what changed between `75fa26cc` and `2a8d5a46`

From the diff of the two EIP revisions:

- The payload gains a reserved `nonce_keys` list after `chain_id`, which must be empty. The RLP, the signature hash
  and the transaction hash all change.
- `PROOF_COMMIT_FLAG` (`0x8`) is removed. A `PROOF` frame's flags must be zero, and the signature hash always elides
  a proof to `[claim, len(proof)]`.
- `P256_VERIFIER` (`0x81a2`) and `SECP256R1N` are removed.
- `LEANSPHINCS_VERIFIER`: input `key (32) || msg (32) || pk (36) || signature (5,646)`, 5,746 bytes in all;
  `key == keccak256(pk)`; the scheme signs the 36-byte message `msg || 0x00000000`; 21,200 gas (830 Keccak-f
  permutations). Before: a 32-byte public key as the claim key, a 7,740-byte signature, 13,200 gas.
- The calldata floor is `FRAME_TX_INTRINSIC_COST + 64 * sum(len(rlp(frame)))`. Before: the intrinsic cost, the
  per-frame cost, the value-transfer cost and 16 gas per floor token of `frame.data`.
- The default code gains the set-delegate operation (`SET_DELEGATE_SELECTOR` `0xca5eb5e1`, 24 bytes of data), which
  writes `0xef0101 || delegate` for a sender without code. EIP-7851 is now a requirement of EIP-8141.
- For other transaction types, a sender whose code is `0xef0101 || address` fails the EIP-3607 check.
- `SETSELFDELEGATE` joins the opcodes banned in a validation prefix (public mempool).

## Decisions

- **The activation key stays `bogota-timestamp`.** The user allowed a rename "if that fits". It does not: genesis
  tooling writes `bogotaTime`, EELS names the fork `bogota`, and the note says "Heze (EL `bogota`)". Hegotá is the
  joint upgrade, not the EL fork. A rename would also touch the hive adapter and the Ephemery guard for no gain.
- **The spec directory keeps its name**, `033-bogota-devnet-3` (`docs/development/spec-lifecycle.md`: directories are
  never renamed).
- **EIP-8298 is out.** fukuii never built it, so nothing is removed from code.
- **Withdrawn requirements keep their numbers** (FR-003 to FR-007), because code comments and spec 034 cite them.

## Fixture runs

A run is recorded here with its date, the fukuii commit, the directory replayed and the counts. Until an EIP has a
run here, its state is "built, unverified".

### 2026-12-11: baseline, before any hegota-devnet-0 work

fukuii staging `4103ebc4` (0.14.27), with only the replay taught the `Bogota` network name (T022). Replayed with
`EestFixtureCorpusSpec` over `for_bogota/bogota/` and `for_amsterdamtobogotaattime15k/`: 3,963 tests in 406 files,
**534 passed, 3,429 failed**.

| Directory | Passed / total |
| --- | --- |
| `bogota/eip8141_frame_transactions` | 430 / 1,856 |
| `bogota/eip7851_code_controlled_delegation` | 85 / 1,063 |
| `bogota/eip8151_account_code_restricted_ecrecover` | 3 / 850 |
| `bogota/eip8483_pq_material_registration` | 13 / 138 |
| `berlin/eip2929_gas_cost_increases` (transition) | 0 / 52 |
| `prague/eip7623_increase_calldata_cost` (transition) | 3 / 4 |

The two largest first divergences:

- 2,136 tests: the block is refused with "keyed nonces (EIP-8250) are not active". fukuii reads the new payload's
  `nonce_keys` field as the old keyed-nonce form (T013).
- 433 tests: the block's gas used differs.

The transition tests of earlier forks fail on the block access list: the two EIP-8483 contracts are missing from it,
because fukuii does not make their system calls (T020).

This is a baseline, not a conformance claim: nothing in the hegota-devnet-0 set is verified.

### 2026-12-11: after the EIP-8141 payload, proof-flag and floor changes (T013, T014, T016)

Same filter. Still **534 passed, 3,429 failed**, with the same count in every directory: the failures moved, they did
not clear. The "keyed nonces" refusal is gone (0 tests). Tests that fail only because the two EIP-8483 contracts are
missing from the block access list went from 141 to 1,324, so T020 now gates almost every frame-transaction fixture.

What is left in `bogota/eip8141_frame_transactions` besides T020:

| Tests | First divergence | Task |
| --- | --- | --- |
| 54 | an `0xef0101` delegation | T018 |
| 32 | leanSPHINCS at the new scheme | T015 |
| 10 | `transaction_to_verifier`, non-zero value: gas used 816,400 against 1,000,000 (the EIP-8037 new-account state gas on a top-level halt) | open |
| 7 | system-address block access list, request dequeue, warmth, a verifier delegated to a precompile | open |

`for_amsterdam/` (27,276 tests) passes on the same code, so the frame changes did not move Amsterdam.

### 2026-12-12: after leanSPHINCS at lean-sphincs `e03316d` (T015)

`local/work` at `6a7af785` (T013, T014, T016, T020 and the crypto half of T015) plus the root half of T015 (the
verifier at 5,746 bytes, `key == keccak256(pk)`, 21,200 gas). Same filter: **2,521 passed, 1,442 failed**, against
2,492 on the same tree before the change.

| Directory | Before | After |
| --- | --- | --- |
| `bogota/eip8141_frame_transactions` | 1,752 / 1,856 | 1,786 / 1,856 |
| `bogota/eip7851_code_controlled_delegation` | 219 / 1,063 | 214 / 1,063 |
| `bogota/eip8151_account_code_restricted_ecrecover` | 327 / 850 | 327 / 850 |
| `bogota/eip8483_pq_material_registration` | 138 / 138 | 138 / 138 |
| `berlin/eip2929_gas_cost_increases`, `prague/eip7623_increase_calldata_cost` (transition) | 56 / 56 | 56 / 56 |

"the claim does not hold" was the first divergence of 47 tests before and of none after. 34 eip8141 tests now pass.
The five eip7851 tests that stopped passing are `retired_key_signs_no_transaction[…retired_earlier_in_the_block]`:
before, the retiring frame transaction's leanSPHINCS proof failed, so the block was refused and matched the expected
`SENDER_NOT_EOA` by accident; now the retirement runs and the ECDSA transaction after it in the block must be refused
as from an ECDSA-disabled account, which is T018. The other leanSPHINCS-dependent eip7851 migration tests now get
past the proof and diverge on the state root or receipts after it (T018).

What is left in `bogota/eip8141_frame_transactions`:

| Tests | First divergence | Task |
| --- | --- | --- |
| 55 | an `0xef0101` delegation (`delegation_designation_ecdsa_disabled`), one of them also an ECRECOVER in the pure context | T017, T018 |
| 10 | `transaction_to_verifier`, non-zero value, both verifiers: gas used 816,400 against 1,000,000 (781,210 against 964,810 for type 4) | B-851 |
| 3 | ECRECOVER in the pure context (`contract_verifier_wrapping_signature_precompile[ecrecover]`, `pure_context_staticcall[…ecdsa_enabled-ecrecover_precompile]`, `pure_context_staticcall_to_each_precompile[0x01]`) | T019 |
| 2 | `seeded_address_is_warm[seeded_precompile-access_target-*]`: receipts | open |

`for_amsterdam/` stays at 27,276 / 27,276. leanVM (`py-lean-pq==0.23.0b3`) was compared with fukuii on every fixture
input and on random signatures: `src/test/resources/eip8141/lean-sphincs-e03316d/SOURCE.md`.

### 2026-12-12: after EIP-8151 (T019)

`local/work` at `39a80262` (T013–T016, T020) plus T019 in the working tree: `EllipticCurveRecovery.run` under
`eip8151Enabled`, set by the Bogotá overlay, which also turns on the pure-context halt for a `STATICCALL` to `0x01`.
Same filter: **3,042 passed, 921 failed**, against 2,521 on the same tree before. No test that passed before fails.

| Directory | Before | After |
| --- | --- | --- |
| `bogota/eip8141_frame_transactions` | 1,786 / 1,856 | 1,790 / 1,856 |
| `bogota/eip7851_code_controlled_delegation` | 214 / 1,063 | 214 / 1,063 |
| `bogota/eip8151_account_code_restricted_ecrecover` (with its 3 transition tests) | 327 / 850 | 844 / 850 |
| `bogota/eip8483_pq_material_registration` | 138 / 138 | 138 / 138 |
| `berlin/eip2929_gas_cost_increases`, `prague/eip7623_increase_calldata_cost` (transition) | 56 / 56 | 56 / 56 |

The four ECRECOVER pure-context tests of eip8141 now pass, among them the `ecdsa_disabled` one counted with the
`0xef0101` row above. The three eip8151 tests that expect `TYPE_6_INVALID_FRAME_EXECUTION` (`verify_frame_cannot_vouch`
with an owner that has code, `verify_frame_recovers_owner[contract]`) are refused before execution.

EELS (devnets/hegota/0 @58942c65) and the EIP text at `78597b80` agree on every rule fukuii implements: the order
(3,000, recovery, the code-check charge before any access, warm, record, read), 6,100 cold and 3,200 warm, empty output
with success for a rejected account, the strict 23-byte `0xef0100` check, and the vouch slot over the four words as
recovery read them. Two points the EIP leaves to EELS: the input is zero-padded or truncated to 128 bytes before the
slot is derived, and the "pure context" that forbids ECRECOVER is a proof frame's contract verifier only (VERIFY frames
may call it; they just cannot vouch).

What is left:

| Tests | Directory | First divergence | Task |
| --- | --- | --- | --- |
| 6 | eip8151 `code_controlled_delegation` | gas used: `SETSELFDELEGATE` and the `0xef0101` indicator | T017, T018 |
| 54 | eip8141 | an `0xef0101` delegation (`delegation_designation_ecdsa_disabled`) | T017, T018 |
| 10 | eip8141 | `transaction_to_verifier`, non-zero value | B-851 |
| 2 | eip8141 | `seeded_address_is_warm[seeded_precompile-access_target-*]`: a frame that targets a precompile hands back an empty accessed set, which `FrameTxExecutor.completed` adopts as the next frame's warm set | open |

The two `seeded_precompile` tests pass when `FrameTxExecutor.completed` keeps the frame's warm addresses and slots
(`s.warm ++ r.accessedAddresses`, `s.warmStorage ++ r.accessedStorageKeys`): a diagnostic run of `eip8141/warmth/`
went to 273 / 273 with that change, which was then reverted (not part of T019). `for_amsterdam/` stays at
27,276 / 27,276.

### 2026-12-12: after EIP-7851 (T018) and the set-delegate operation (T017)

`local/work` at `b6046127` (T013–T016, T019, T020) plus T017 and T018 in the working tree: `EvmConfig.eip7851Enabled`,
set by the Bogotá overlay, and `SETSELFDELEGATE` in `BogotaOpCodes`. Same filter: **3,951 passed, 12 failed**, against
3,042 on the same tree before. No test that passed before fails.

| Directory | Before | After |
| --- | --- | --- |
| `bogota/eip7851_code_controlled_delegation` (with its 2 transition tests) | 214 / 1,063 | 1,063 / 1,063 |
| `bogota/eip8141_frame_transactions` | 1,790 / 1,856 | 1,844 / 1,856 |
| `bogota/eip8151_account_code_restricted_ecrecover` | 844 / 850 | 850 / 850 |
| `bogota/eip8483_pq_material_registration` | 138 / 138 | 138 / 138 |
| `berlin/eip2929_gas_cost_increases`, `prague/eip7623_increase_calldata_cost` (transition) | 56 / 56 | 56 / 56 |

`for_amsterdam/` stays at 27,276 / 27,276.

What fukuii does, from EELS devnets/hegota/0 @58942c65 (`vm/eoa_delegation.py`, `vm/instructions/system.py`
`setselfdelegate`, `state_tracker.py`, `vm/interpreter.py` `process_top_level`, `vm/frame_interpreter.py`):

- Every site that follows a delegation reads `0xef0100` or `0xef0101` at Bogotá (`EvmConfig.delegationTarget`): code
  resolution, the CALL-family access charge, warming and block-access-list read, the EIP-2780 top-level dispatch
  charge, the transaction and system-call BAL reads, a frame's target and a proof frame's verifier test. EIP-3607 and
  EIP-8151 keep the strict `0xef0100` predicate. EXTCODE* return the raw indicator, as before.
- An authority whose code is `0xef0101` makes its authorization invalid, after it is warmed, as one with other code.
- The sender rule is the EIP-3607 check already in `validateSenderIsEoa`, which reads the world, so an indicator
  written earlier in the block is seen (the five `retired_earlier_in_the_block` cases).
- The pending indicators ride with transient storage through ProgramContext, ProgramState and ProgramResult, adopted
  by a parent from a successful child only, and `VM.run` writes them when the top-level frame succeeds.

Where the EIP text (@3e077bf4; EIP-8141 @2a8d5a46) and EELS differ, and what fukuii follows:

| Point | EIP | EELS | fukuii |
| --- | --- | --- | --- |
| When the 100 is charged | "for each execution attempt" | after the halting checks | EELS's outcome; every failing check consumes the frame's gas, so the two agree |
| Static context against the stack | silent | static first | static first (`availableInContext`) |
| SETSELFDELEGATE in a validation prefix | "should be banned" | no rule (not consensus) | a predicate for the pool, `SelfDelegateOpCode.bannedInValidationPrefix` (B-844) |
| The sender's error | "invalid" | `InvalidSenderError("ECDSA-disabled delegation")` after the not-EOA check | one check: SENDER_NOT_EOA |
| Set-delegate's write | "made when the frame ends" | `set_code` as the operation's last step | written at once; the same, as nothing follows it in the frame |

The set-delegate operation creates the sender's account if it is absent and sets its code hash at once: the world's
`saveCode` leaves the account's hash to persist time, and without it a later frame's approval saw an absent sender and
charged the creation again (`pays_for_an_account_that_does_not_exist_yet[sender_does_not_exist]` and the five
`…charges_the_creation_again` / `halts_below_its_cost_for_an_account_that_does_not_exist_yet` cases).

What is left:

| Tests | Directory | First divergence | Task |
| --- | --- | --- | --- |
| 10 | eip8141 | `transaction_to_verifier`, non-zero value | B-851 |
| 2 | eip8141 | `seeded_address_is_warm[seeded_precompile-access_target-*]` (see the T019 note above) | B-854 |

### 2026-12-12: after B-854 (frame journal) and B-851 (a transaction to a verifier)

`local/work` at `62909b20` (T013–T020) plus B-854 and B-851 in the working tree. Same filter: **3,963 passed, 0
failed**, against 3,951 on the same tree before. No test that passed before fails. `for_amsterdam/` stays at
27,276 / 27,276.

| Directory | Before | After |
| --- | --- | --- |
| `bogota/eip8141_frame_transactions` | 1,844 / 1,856 | 1,856 / 1,856 |
| `bogota/eip7851_code_controlled_delegation` (with its 2 transition tests) | 1,063 / 1,063 | 1,063 / 1,063 |
| `bogota/eip8151_account_code_restricted_ecrecover` | 850 / 850 | 850 / 850 |
| `bogota/eip8483_pq_material_registration` | 138 / 138 | 138 / 138 |
| `berlin/eip2929_gas_cost_increases`, `prague/eip7623_increase_calldata_cost` (transition) | 56 / 56 | 56 / 56 |

- **B-854.** `FrameTxExecutor.completed` replaced the transaction's warm addresses, warm slots, deletions and created
  set with a successful frame's. A frame that runs code hands them back whole, but a precompile hands back only what it
  added (the VM's contract is that a caller merges, as `CallOp` does), so a frame targeting a precompile cooled every
  earlier access and dropped earlier deletions and created addresses. EELS `execute_frame` extends the journal on
  success (`warm_addresses.update`, `warm_storage_keys.update`, `accounts_to_delete |=` in
  `incorporate_frame_outcome`; `created_accounts` lives in the transaction state) and leaves it untouched when the
  frame fails. fukuii now does the same. The deletion and created-set halves have no fixture; `FrameTxExecutionSpec`
  covers them (a CREATE whose initcode self-destructs, then an identity frame: the account is gone; a CREATE into a
  pre-funded address, an identity frame, then a frame that self-destructs it: cleared, balance kept, as
  `clear_account_preserving_balance`). Both tests fail with the old merge.
- **B-851.** A type 0–4 transaction sending value to `0x81a1` or `0x81a3` pays EIP-2780's NEW_ACCOUNT charge before
  dispatch (the address is dead). EELS then halts in `process_call` (`CallToProtocolVerifier`) and settles the frame as
  every halted frame: `restore_state_gas` returns the spill to gas_left and resets the reservoir to the baseline, and
  `forfeit_remaining_gas` burns gas_left. So the charge is undone as state gas: from the reservoir it is refilled, from
  gas_left it is consumed as execution gas. fukuii's verifier branch in `VM.call` built its result with
  `invalidCallResult`, which keeps the context's state-gas counters, so the 183,600 stayed as state gas and the header's
  `max(execution, state)` read 816,400 instead of 1,000,000. The branch now restores to the baseline as every other
  halted frame does (code frames in `ProgramState.toResult`, precompiles in `PrecompiledContracts.frameResult`). The
  branch is reached only with `eip8141Enabled`; a sub-call's context has no spill and its baseline is its reservoir,
  so there it changes nothing. The general EIP-8037 rule was already right; only this Bogotá branch skipped it.
- **Set-delegate review** (beacon's T017, against EELS `execute_default_set_delegate_code` and `execute_frame`): entry
  access, then the VERIFY default code, then the caller's balance, then the set-delegate test, before the new-account
  charge and the delegation access, as EELS orders them; malformed data, a zero delegate or no secp256k1 claim of the
  sender over the signature hash reverts with the entry access charged; NEW_ACCOUNT (if the sender is dead) and
  AUTH_BASE in state gas and ACCOUNT_WRITE in execution gas, any shortfall halting with the execution limit consumed,
  no state gas and nothing written (EELS charges in sequence, but every charge is all-or-nothing and nothing precedes
  the write, so the outcome is the same); the write is immediate; a batch unroll restores the world snapshot; no logs,
  no refund; the sender's warmth kept on success only. Setting the code hash at once is consistent with EIP-7928, whose
  code changes come from the pre and post code hash (`BlockAccessListBuilder`). No defect found.

**The rest of the release** (first run, same tree). `EestBlockchainReplay` models Paris and the timestamp forks after
it, and the `XToYAtTime15k` transitions between them; every directory it models passes:

| Directory | Passed / total |
| --- | --- |
| `for_bogota/` outside `bogota/` (the older forks' tests filled at Bogotá) | 34,292 / 34,292 |
| `for_paris/` | 5,961 / 5,961 |
| `for_shanghai/` | 6,206 / 6,206 |
| `for_cancun/` | 13,544 / 13,544 |
| `for_prague/` | 17,236 / 17,236 |
| `for_osaka/` | 18,304 / 18,304 |
| `for_bpo1/`, `for_bpo2/` | 190 / 190, 190 / 190 |
| `for_paristoshanghaiattime15k/`, `for_shanghaitocancunattime15k/`, `for_cancuntopragueattime15k/` | 40 / 40, 60 / 60, 87 / 87 |
| `for_praguetoosakaattime15k/`, `for_osakatobpo1attime15k/`, `for_bpo1tobpo2attime15k/` | 66 / 66, 25 / 25, 24 / 24 |
| `for_bpo2toamsterdamattime15k/` | 193 / 193 |

Not run, because the replay does not model the network: the pre-Paris forks (`for_frontier`, `for_homestead`,
`for_tangerinewhistle`, `for_spuriousdragon`, `for_byzantium`, `for_constantinoplefix`, `for_istanbul`, `for_berlin`,
`for_london`; 34,254 tests) and the eight BPO-parameter variants (`for_amsterdambpoincrease`, `for_amsterdambpodecrease`,
`for_bogotabpoincrease`, `for_bogotabpodecrease` and their four `…attime15k` transitions; 859 tests).
