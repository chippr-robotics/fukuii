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

## Pool and wire for type 0x06 (2026-12-12)

The design for T007, T008, T009 and T021. The pins are the ones above. Line numbers of EIP-8141 are in `eip-8141.md`
at `2a8d5a46`. Every rule here is public-mempool policy, not consensus (EIP-8141 § Mempool, EIP-7851 § Public
Mempool, EIP-8151 § Public Mempool). EIP-7851's inclusion rule is the one exception.

### The rules at the pins

MUST: required for the pool to be safe, or written as a MUST or "must". Policy: a node's choice, with the default
noted.

| Rule | Section | Class |
|---|---|---|
| `MAX_VERIFY_GAS` 100 000, `MAX_VERIFY_STATE_GAS` 500 000, `MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER` 1 | 8141 § Mempool, Constants | MUST |
| Pool rules cover the validation prefix only: the frames up to and including the one that sets `payer` | § Validation Prefix; § Validation prefix and execution body | MUST |
| The prefix may depend only on tx fields; the timestamp, through the expiry verifier; the sender's nonce, code and storage; a deploy frame's factory code; a paymaster under reservation or the cap; and the code of other existing non-delegated contracts | § Policy Summary | MUST |
| Four recognised prefixes: `[self_verify]`, `[deploy, self_verify]`, `[only_verify, pay]`, `[deploy, only_verify, pay]`. Each may have leading `proof` frames and one `expiry_verify` after them | § Recognized Validation Prefixes, § Mode Subclassifications | MUST |
| Structural rules 1-8: flags equal to the `APPROVE` scope; no `ATOMIC_BATCH_FLAG` in the prefix; the summed `limits.execution` and `limits.state` within the caps; stop at `payer`; no VERIFY frame after the prefix | § Structural Rules | MUST |
| A frame tx whose expiry deadline is below the current block timestamp is dropped | § Expiry Verifier Frame | MUST |
| Direct evaluation of protocol-defined frames, under the same limits; its dependency set is sender code hash, nonce and balance, payer code hash and balance, `EXPIRY_VERIFIER` code, and timestamp | § Direct Evaluation | Policy (MAY); its limits are MUST |
| Trace rules: a revert, a missing `APPROVE`, work over `MAX_VERIFY_GAS`, a banned opcode, a state write outside the first deploy, a foreign SLOAD, a CALL or EXTCODE to a non-contract or delegated address, a bad proof verifier, a deploy that installs no code | § Validation Trace Rules | MUST |
| Banned opcodes: GASPRICE, BLOCKHASH, COINBASE, TIMESTAMP (except the canonical expiry verifier), NUMBER, PREVRANDAO, GASLIMIT, BASEFEE, BLOBBASEFEE, SLOTNUM, GAS (except before a call, or in a proof frame), CREATE, CREATE2, SETDELEGATE (except in the first deploy), INVALID, SELFDESTRUCT, SETSELFDELEGATE, BALANCE, SELFBALANCE, SSTORE (except to the sender in the deploy) | § Banned Opcodes; 7851 § Public Mempool | MUST |
| `0xef0101` accounts count as mutable code, like an EIP-7702 delegation | 7851 § Public Mempool | MUST (it feeds the delegated-target clauses) |
| Canonical paymaster: matched by its own and its pay helper's code, not traced; `balance − reserved − pending_withdrawal ≥ max_fee` | § Canonical Paymaster Exception, § Canonical paymaster | Policy to take it; MUST once taken |
| Non-canonical paymaster: `balance − reserved ≥ max_fee`, and fewer than 1 pending tx using it | § Non-canonical paymaster | MUST |
| Every payer's summed pending `max_fee` ≤ its balance. An empty-code sponsor is bound by this rule alone | § Replacement and Eviction | MUST |
| Acceptance order: static constraints first, then the prefix shape and limits, then one pending frame tx per sender, then protocol-verifier claims before any state read, then simulation | § Acceptance Algorithm | Order MUST; one per sender is SHOULD |
| Replacement keyed by `(sender, nonce)`; raise both `max_fee` and the tip by the bump (10% by convention); the reservation moves with a payer change | § Replacement and Eviction | Keying MUST; the bump size is policy |
| Eviction order: invalid, then nearest expiry, then lowest tip; evicted txs are not re-propagated | § Replacement and Eviction | Order is policy; no re-propagation is MUST |
| A producer bounds the unpaid build attempts per frame tx, and may evict after more than one | § Replacement and Eviction | Policy |
| Revalidate at each block only the txs whose tracked dependencies it touched | § Revalidation | MUST |
| ECDSA-authenticated txs from a `0xef0101` sender: "Transaction pools must reject"; at a new block they "should also evict" | 7851 § Validation | Reject MUST, evict SHOULD (done: T021) |
| `ecRecover` code reads in the prefix are signer dependencies, with their code class; revalidate when a class changes, either way | 8151 § Signer Dependencies | MUST in effect (a third-party dependency). Built (P7): "The EIP-8151 signer limit as built" below |
| Pending limit per recovered address, split between a reserved sig-hash share and a smaller other-digest share; pay-frame recoveries counted per paymaster | 8151 § Pending Transaction Limit | The split is MUST; the numbers are unspecified. Built (P7) with `txPool.frame-signers` 16 / 4, FUKUII POLICY, accepted by the owner (2026-12-12) |
| Announce and fetch by payload hash (`keccak256(0x06 \|\| payload)`), never by tx hash, which variants with other proofs share (B-1010, EIP @ `ae109e38`). A blob-carrying frame tx goes in the EIP-7594 wrapper, validated as EIP-7594, and never in full `Transactions`. Plain payload in `BlockBodies` | 8141 § Networking | MUST |

### What fukuii does now

- **The pool takes type 0x06 from Bogotá (T007 P3, P4)** and refuses it at every earlier fork and on ETC:
  `TxAdmission.typeRejection` first, then `FramePoolAdmission`. Since P4 the peer path is the local path: see "Gossip
  as built (P4)" below. The sentence this replaces ("refuses type 0x06 at every fork", "T088") is history.
- **The proposer is ready.** It keeps a blob frame tx only with its sidecar (`EngineApiService.scala:1602-1610`). It
  checks nonces in `executableAtParent` (`:1689`). It executes frame txs through import's `FrameTxExecutor`
  (`BlockPreparator.scala:463, 994`).
- **T008, selection side done (2026-12-12, beacon's review of P3).** `ProposerTxSelection.payable` asks a frame tx's
  fee budget, `max_fee >= required_max_fee` at the child's base fee and blob base fee (8141 § Fee budget), the check
  import applies; before, its tip was never negative, so an underpriced one was selected on every build and cost a
  retry. `effectiveTip` reads the blob base fee for a frame tx. T008 stays open until P8 lets a blob-carrying frame
  tx into the pool and a build with one is tested end to end.
- **T021 is done.** The sender's code is checked in the order nonce, sender code, balance. Where EIP-7851 is active,
  `PendingTransactionsManager.evictEcdsaDisabledSenders` runs at each `HeadReset`
  (`TxAdmission.ecdsaDisabledRejection`). See below for what it leaves open. Since B-859 the admission check is the
  whole of EIP-3607 on every chain (`TxAdmission.senderCodeRejection`: any sender code but an active EIP-7702
  delegation is refused; forge's review, 2026-12-12); the eviction stays the EIP-7851 half, gated on Bogotá.

### Reference clients, `hegota-devnet-0` branches (tips of 2026-12-11)

| Client | Commit | Pool behaviour |
|---|---|---|
| go-ethereum | `94a7e8fa45a739957559a82d39a26afea4389969` | Separate subpool `core/txpool/framepool/` (see below) |
| Nethermind | `5a0cbab42318f30574d1ef83e15532e369f7af7a` | 7851 eviction `TxPool.cs:3045, 3102-3111`, gated `IsEip7851Enabled` (`:2494, 2659`); requests no type-6 hash before 8141 (`Eth68ProtocolHandler.cs:292-304`); verifies a frame sidecar in full on arrival (`Eth72ProtocolHandler.cs:1765-1782`) |
| reth | `e1b509a149564d4e40d3240f922a9e3c5fdd5d2f` | 7851 admission `transaction-pool/src/validate/eth.rs:885-905`; eviction of only the accounts whose code hash the block changed, frame txs kept (`maintain.rs:651-672`); penalises a blob frame tx in a full broadcast (`net/network/src/transactions/mod.rs:4422-4458`) |
| Erigon | `d4f6781d0442970d929dc9e15d960cd12eb88da7` | 7851 admission `txnprovider/txpool/pool.go:2926-2940`, gated `isBogota`; any code but an ECDSA-enabled delegation is refused; missing code is an error; frame blobs need a version-1 wrapper (`pool_txn_parser.go:283-356`) |
| Besu | `4516f641c8ff498e800aa9728c14d5e6de5fa109` | Wrapper codec `FramePooledTransactionDecoder.java`/`Encoder.java`; its encoder can emit a 4-item, version-less wrapper that fukuii and Erigon refuse. Pool not read |

go-ethereum's framepool:
- **Capacity.** One publicly valid frame tx per sender, no nonce gaps, 1024 slots of 32 KiB, 10% bump (`framepool.go:80-93`,
  `config.go`).
- **No blobs.** Blob-carrying frame txs are refused (`txpool/validation.go:90-95`).
- **No canonical-paymaster exception.** A coded payer is under the cap of 1, and every payer's
  `Σ maxCost ≤ head balance` (`framepool.go:87-88`, `admission.go:249-268`).
- **Prefix classification** with overflow-safe sums: `prefix.go` `ClassifyPrefix`.
- **Static check** before sender recovery: `validation.go:96-100`.
- **Claims** verified before state: `admission.go:67-98`.
- **Traced simulation** up to the payer: `simulate.go`. It bans the listed opcodes, a GAS not followed by a call,
  value-bearing calls, foreign storage, delegated or empty nested targets, and (a rule of its own) `FRAMEPARAM`
  gas-used. Code reads go through a wrapper that records dependencies.
- **Reset** revalidates through block access lists, and re-simulates only when something other than a balance
  changed: `reset.go`.
- **Other types.** `IsEOA` applies all of EIP-3607 at admission (`validation.go:249-254, 306-308`) and at every reset
  (`legacypool.go:1546`), on every fork.
- **Peers.** Each frame tx rejected after its validation code ran adds 40 ms of debt. At 10 s of debt the peer's frame
  txs are withheld; peers are never dropped (`eth/fetcher/tx_fetcher.go:86-118`).

No client bumps the eth version for EIP-8141. Frame receipts agree, byte for byte, across go-ethereum
(`eth/protocols/eth/receipt.go:34-98`), Besu, Nethermind, ethrex and fukuii.

### Recommended first slice, and the shortcuts not taken

**The first slice admits, from RPC and from peers, only prefixes that direct evaluation can judge:**
- proof frames to a protocol verifier;
- `self_verify` on an empty-code sender, through default code (a SECP256K1 claim);
- optionally, the canonical expiry frame.

**Refused in the first slice:**
- deploy frames;
- `pay` frames;
- blob-carrying frame txs (as go-ethereum).

**Limits:**
- one pending frame tx per sender;
- the payer is the sender;
- `Σ max_fee ≤ balance`;
- the prefix caps.

**Admission order:** static constraints first, then claims, then any state read.

**At each `HeadReset`:** re-read the sender's nonce, balance and code, and drop expired deadlines.

No EVM runs for a peer's transaction. The exposure is the cost of claim verification, which the caps and the
claims-first order bound. leanSPHINCS verification has not been benchmarked yet, and a per-peer rate needs that number
(measured since, B-865: "What one refused frame transaction costs the pool" below).
Every refusal here is narrower than the EIP, which allows that ("Transactions outside these rules may be accepted into
a local or private mempool, but must not be propagated").

The next slice is the one the devnet exercises: `self_verify` on accounts with code (PQ wallets checking
`HASCLAIM(LEANSPHINCS, …)`), which needs a traced prefix simulator.

| Shortcut not taken | Exposure |
|---|---|
| Admit any prefix untraced "because it is a devnet" | One block can invalidate an unbounded number of pending txs, and every peer tx runs up to `MAX_VERIFY_GAS` with nothing tracked. This is the attack the EIP's mempool rules exist for, and a devnet build becomes a release build |
| Local submission only, no peer admission | Safe, but frame txs sent to other clients never reach a fukuii proposer, so the devnet sees fukuii build none of them |
| Paymasters without the reservation and the cap | One balance change by the payer evicts every tx it sponsors |
| `ecRecover` in a prefix without the 8151 split limit | One key adopting code invalidates every dependent tx; anyone holding a public key can fill the other-digest share |
| Blob-carrying frame txs before the sidecar checks | The pool would store, relay and build on an unverified sidecar |

### What P3 built, and where it differs from the recommendation (2026-12-12)

P3 (`FramePoolAdmission`, `TxAdmission`, `PendingTransactionsManager`) admits the first slice's prefixes **from RPC
only**. The differences:
- **Peers.** A peer's frame tx is refused after the type gate and before any claim or state read
  (`TxAdmission.peerFrameRejection`, "spec 033 T007 P4"). The pool neither announces, serves nor fetches type 0x06.
  Peer admission and gossip are P4.
- **Senders with code** are refused ("P5"), as are proof frames to a contract verifier. Deploy and `pay` frames are
  "P6", blob-carrying frame txs "P8". Each refusal names its slice. (Superseded by P5 below: both are simulated
  now, from local submission and a reorganisation.)
- **Nonce** must equal the state nonce (go-ethereum's framepool), so there are no gaps.
- **Reservation across types**, as go-ethereum's reserver: a sender with a pending frame tx cannot pool another type,
  and the reverse. A sender holding a pending authorization is refused as in-flight.
- **Replacement** at the same (sender, nonce) needs +10% on both `max_fee` and `max_priority_fee`. Any other second
  frame tx from the sender is refused.
- **Expiry** is evaluated directly: the canonical code hash at `EXPIRY_VERIFIER`, gas ≥ cold access plus the passing
  path's opcode gas from the fee schedule (3000 + 51 at Bogotá), and a deadline not before the head's timestamp. No
  fixture at `tests-hegota-devnet@v0.1.0` has a mempool-shaped expiry prefix (the fixtures put it after `self_verify`),
  so expiry is covered by synthetic tests only.
- **`self_verify`** uses `FrameTransaction.defaultVerifyApproves`, the decision `FrameTxExecutor` runs for default
  code (a pure extraction from the executor), and checks the frame's gas covers the warm access and, for a dead
  sender, the new-account state gas.
- **At each `HeadReset`**, every pooled frame tx is re-checked (type gate, nonce, balance, code, expiry) without
  claims or execution; a re-org's re-injected frame txs pass the local path.

### Wire gaps for type 0x06 (T009)

1. **Chain config.** A hegota-devnet-0 chain config, its fork id and its bootnodes. Waits for genesis.
2. **Fetching what the pool refuses.** `PendingTransactionsManager.requestUnknownAnnouncedHashes` (`:639-668`) fetches
   every announced type-6 hash, which the pool then refuses: peer-controlled bandwidth for nothing. Gate it on pool
   policy, as Nethermind does. Done in P3: no type-6 hash is fetched until P4.
3. **Type-6 sidecar checks (B-901; the build and `testing_*` checks were B-754).** Blob, commitment and proof
   counts; at most 6 blobs; at least one; version `0x01`; KZG cell proofs; `dropsPeer` for each. Today
   `TxAdmission.peerDeliveryRejection`,
   `peerSidecarRejection`, `blobRejection` and `PendingTransactionsManager.withValidSidecars` (`:838-870`) match
   `BlobTransaction` only. Refusing blob frame txs in the pool, as go-ethereum does, is the alternative.
4. **Static constraints on the peer path.** `FrameTransaction.staticViolation` runs only in block validation
   (`StdSignedTransactionValidator.scala:160`). It must run before any sender-state read.
5. **eth/72.** fukuii strips blobs from any network form (`PendingTransactionsManager.scala:607-611, 1354-1357`), but
   other clients send and expect a frame wrapper whole. Strip type 3 only. This matters only if eth/72 is negotiated
   on the devnet; fukuii advertises it only in the hive config.
6. **Receipts over eth/70-71.** Frame receipts have no end-to-end test through `GetReceipts69/70`. The code appears
   correct.
7. **Besu's version-less wrapper.** fukuii refuses Besu's 4-item wrapper. Leave it unless the EIP changes.
8. **`TxTypeGate.activeTypes`** (`TxAdmission.scala:74-90`) leaves out 0x06. It feeds the RPC defaults. Add 0x06 when
   the pool admits it. Done in P3, where Bogotá is active.

**Peer scoring.** Disconnect, as for type 3, on:
- malformed input: a wrapper that is not 5 items or has a version other than `0x01`, a commitment count or hash
  mismatch, a payload that does not decode;
- a missing or unexpected wrapper;
- failed blob, proof or cap counts, or a failed KZG check;
- a blob frame tx in `Transactions`;
- an announced type or size that the delivery contradicts.

Do not disconnect on policy refusals: static-constraint violations, an expired deadline, an unrecognised prefix, a
prefix over the caps, a failed claim, a payer reservation, an underpriced replacement, nonce or funds. Drop the tx,
and charge per-peer debt when the prefix ran code, as go-ethereum does. The pool must report "rejected after
evaluation" apart from "rejected statically" so that the wire layer can charge the debt.

### What one refused frame transaction costs the pool (B-865, 2026-12-12)

Pins: EIP-8141 @ `2a8d5a46` ("Mempool": `MAX_VERIFY_GAS` 100,000, "Acceptance Algorithm", "Direct Evaluation",
"Validation Trace Rules"); leanSPHINCS `ethereum/lean-sphincs@e03316d`; fixtures `tests-hegota-devnet@v0.1.0`;
go-ethereum `hegota-devnet-0` @ `94a7e8fa45a739957559a82d39a26afea4389969`. fukuii at `a1e566d2` (P6).

**Method.** `src/benchmark/.../transactions/FramePoolValidationCostBenchmark.scala`, run as
`sbt "Benchmark / testOnly *FramePoolValidationCostBenchmark"` (tagged `BenchmarkTest`; it asserts outcomes only,
never time). Host: Intel Xeon Processor @ 2.10GHz, 4 vCPUs, 15 GiB, OpenJDK 21.0.13.1, Scala 3.9.0, a shared
container. Each case warms up for at least 1 s (at least 10 runs), then is timed run by run for at least 2 s (at
least 30 runs, at most 20,000; precompiles 0.5 s and 1.5 s; simulations at least 20 runs). Median and p99 below; the
log has min and max. Chain: Sepolia's config with Bogotá active. State: the Hash-keyed MPT over an in-memory store
(`EphemDataSource`). The leanSPHINCS input is a valid one from the fixtures (`crypto/src/test/resources/leansphincs/`).
The secp256k1 claims are fresh keys signing random messages.

A claim's message is the proof frame's `data[32:64]` when that word is not zero ("Proof Frames"). A peer can therefore
fill a transaction with valid claims it did not sign for this transaction: replayed fixture signatures, or its own
signatures over any message. Changing the nonce gives a new hash. So a refused transaction costs the attacker nothing
to make, and `RefusedHashes` does not slow it down.

**1. Protocol verifiers, per verify call.** `P256_VERIFIER` was removed at `2a8d5a46`. The P256VERIFY precompile is
shown in its place, since a traced prefix can call it.

| Verifier | Input | Gas | Median | p99 | ns/gas |
|---|---|---|---|---|---|
| `SECP256K1_VERIFIER` | valid | 3,000 | 1,463 µs | 3,500 µs | **488** |
| `LEANSPHINCS_VERIFIER` | valid | 21,200 | 427 µs | 695 µs | 20.2 |
| `LEANSPHINCS_VERIFIER` | invalid, last signature byte (fails at the root comparison, every hash run) | 21,200 | 402 µs | 665 µs | 19.0 |
| `LEANSPHINCS_VERIFIER` | invalid, randomizer byte | 21,200 | 96 µs | 160 µs | 4.5 |
| `LEANSPHINCS_VERIFIER` | `key != keccak256(pk)` | 21,200 | 1.4 µs | 2.4 µs | 0.06 |
| P256VERIFY (0x100) | valid | 6,900 | 628 µs | 869 µs | 91 |

**2. Pool admission, by stage.** `FramePoolAdmission.admission` covers the static constraints, the prefix and the
claims. `stateRejection` is direct evaluation. `simulationRejection` is the traced simulation.

| Transaction | Size | Decode + tx hash | Static + prefix + claims | Direct evaluation | Refused as |
|---|---|---|---|---|---|
| `[secp256k1 proof, self_verify]` (the common case) | 251 B | 8 µs | 1.57 ms | 10 µs | admitted |
| `[4 secp256k1, 3 leanSPHINCS, 1 leanSPHINCS invalid late, self_verify]` | 23,861 B | 110 µs | 7.85 ms (p99 12.5) | not reached | `FrameClaim(7)` |
| `[4 secp256k1, 4 leanSPHINCS, self_verify]` | 23,861 B | 109 µs | 7.85 ms (p99 10.9) | 19 µs | `FrameValidation` (no claim of the sender) |
| **`[32 secp256k1, self_verify]`**, 99,300 gas | 5,273 B | 72 µs | **51.5 ms (p99 88.2)** | 55 µs | `FrameValidation` |

The traced simulation uses a wallet whose `self_verify` (100,000 gas, the whole of `MAX_VERIFY_GAS`) loops on one
operation until it runs out of gas. Every candidate the trace rules allow was tried. The worst eight, and the
baseline:

| Wallet code | Median | p99 | ns per verify gas |
|---|---|---|---|
| EXTCODEHASH of a 24 KiB contract, warm | **61.1 ms** | 108.5 ms | **611** |
| STATICCALL ECRECOVER | 47.6 ms | 75.8 ms | 476 |
| STATICCALL BN254 MUL (scalar 2^256 − 1) | 44.1 ms | 53.0 ms | 441 |
| STATICCALL BN254 PAIRING, k = 1 | 31.8 ms | 39.2 ms | 318 |
| STATICCALL a contract whose code is STOP | 12.7 ms | 22.5 ms | 127 |
| STATICCALL P256VERIFY | 9.2 ms | 11.7 ms | 92 |
| STATICCALL BLAKE2F, 12 rounds | 9.0 ms | 16.3 ms | 90 |
| JUMPDEST PUSH0 JUMP (the interpreter, traced) | 6.8 ms | 9.3 ms | 68 |
| approve only (baseline, admitted) | 0.06 ms | 0.20 ms | — |

Also measured: IDENTITY with 0 bytes 83, BN254 ADD 68, MULMOD 60, MAP_FP2_TO_G2 57, KECCAK256 of 0 or 32 bytes
40–44, MODEXP 1024/1/1024 with an even modulus 23 (the worst MODEXP of 10 shapes under EIP-7883), EXTCODESIZE 15,
EXP 3, EXTCODECOPY 2, a new SLOAD slot each time 2 (ns per gas). Per precompile call, outside the EVM, at its Bogotá
price: ECRECOVER 493, BN254 MUL 400, BN254 PAIRING 324, P256VERIFY 90, BLS MAP_FP2_TO_G2 55, KZG point evaluation 20,
BLAKE2F at 90,000 rounds 15, the heaviest BLS MSM vectors under 100k gas below 1 (ns per gas).

**3. The scratch world.** `BlockchainReader.scratchStateAt` takes 0.2 µs and `FramePrefixSimulator.worldAt` 3.9 µs,
because both are lazy. Running `simulate` on a world built beforehand costs the same as `simulationRejection`, within
noise. This store cannot show what a RocksDB datadir adds. There, every account, code and storage read the prefix
makes is a trie walk of block-cache hits or disk reads: about 38 cold accounts (2,600 gas each) or 47 cold sender
slots (2,100 each) per 100,000 gas. go-ethereum puts its own worst case there ("cold DELEGATECALLs into large
contracts"). Measure it on a synced Sepolia datadir before setting a fixed charge.

**Worst unpaid wall time per refused frame transaction at `MAX_VERIFY_GAS`.** The claims and the simulated frames
share the one 100,000-gas cap (`classify` sums every prefix frame), so the worst case is the worst ns/gas × 100,000:
- direct evaluation, which the peer path runs now (P4): 51.5 ms median, 88 ms p99, from 32 secp256k1 claims;
- simulation (B-858, refused for peers today): 61 ms median, 109 ms p99, from EXTCODEHASH. Without the EXTCODEHASH
  cost below, the worst is ECRECOVER at 48 ms.

go-ethereum estimates its own worst case at 3.4–3.9 ms (`tx_fetcher.go:86-91`). fukuii's is about 15 times that.

**Why it is so high: three hot spots, none in the frame code.**
- **EXTCODEHASH hashed the code on every call** (fixed since, B-869). `vm/OpCode.scala` computed `kec256(code)` where
  go-ethereum reads the account's code hash: a warm EXTCODEHASH of 24 KiB cost 100 gas and about 71 µs. It now returns
  the account's code hash, and hashes code deployed earlier in the block once. Same benchmark row after the fix:
  3.1 ms per 100,000 gas (31 ns/gas, was 611–663), so the simulation's worst case is ECRECOVER at 48 ms.
- **secp256k1 recovery takes 1.46 ms.** `crypto/ECDSASignature.scala:93-125` does four BouncyCastle scalar
  multiplications, one of them `R × n`, a subgroup check that the cofactor-1 curve does not need. It is shared by
  `SECP256K1_VERIFIER`, ECRECOVER and every transaction's sender recovery. A native libsecp256k1 was not measured
  here.
- **BN254 is pure Scala**, at 320–440 ns/gas.

**Mispriced verifier?** No upstream case. leanSPHINCS costs 20 ns/gas, the cheapest verifier per gas in fukuii and
in line with fukuii's own KECCAK256 opcode (40–44 ns/gas through the traced interpreter). Its 21,200 gas covers 812
Keccak calls. An invalid signature costs no more than a valid one. The outlier is secp256k1 at 488 ns/gas, 24 times
leanSPHINCS, but it is priced as ECRECOVER (3,000), and the excess is fukuii's implementation, not the protocol's
price. Nothing here is worth raising with the EIP authors on the data at hand. A comparison against go-ethereum's
verifier timings would settle it.

**go-ethereum's debt at `94a7e8fa`** (`eth/fetcher/tx_fetcher.go`, `core/txpool/framepool/admission.go`):
- `frameRejectThrottle = 40 * time.Millisecond` (`:92`) per transaction rejected with `txpool.ErrValidationExecuted`.
- `maxFrameThrottleChunk = 2 * time.Second` (`:97`): the most debt one delivery sleeps off.
- `frameDebtCeiling = 10 * time.Second` (`:103`).
- `maxFrameDebtors = 4096` (`:109`): an LRU keyed by node ID, kept across disconnects.
- `frameNodeRejectThrottle = frameRejectThrottle / 8` (`:118`): 5 ms of node-wide debt per executed rejection.

How it works:
- Debt decays one-for-one with wall time (`frameDebt.remaining`, `:128-130`).
- Before each batch of 128 (`addTxsBatchSize`, `:79`), a peer whose debt, or the node's, is above the ceiling has its
  frame transactions withheld, undelivered for other announcers (`:451-464`).
- After a batch, `executed × 40 ms` is charged (`:541-544`). The delivery handler then sleeps off up to 2 s
  (`:559-564`), plus 200 ms when more than a quarter of the batch was refused (`:537`).
- Peers are never dropped.
- **Only simulation is charged.** `executed` is set just before `p.simulate` (`admission.go:186`), and `rejected`
  (`:222-227`) marks only those rejections. A claim that fails (`verifyProtocolClaims`, `:133`) and a state check
  before simulation are free.

**What a budget buys.** Debt decays at 1 s per second. A peer charged `c` per refusal that costs the node `W` gets:
- a burst of `ceiling / c` refusals;
- after that, `1/c` refusals a second, which is `W/c` of a core.

| Charge per refusal | Burst before withholding (CPU at W = 51 ms) | Sustained CPU per peer | All peers (node-wide share 1/8) |
|---|---|---|---|
| none (fukuii today, direct evaluation from peers) | unbounded: 256 per response × 51 ms = 13 s of the pool actor | unbounded | unbounded |
| go-ethereum, 40 ms fixed, simulation only | 250 refusals = 12.8 s | 1.3 cores; claim refusals uncharged | 10 cores |
| 500 ms fixed (10 × the worst measured) | 20 = 1.0 s | 0.10 core | 0.8 core |
| 10 × the measured wall time `W` of that refusal | 1.0 s | 0.10 core, whatever `W` is | 0.8 core |

A fixed charge sized for go-ethereum does not bound fukuii.

**The proposal put to the owner (B-858), kept as written.** The owner decided on 2026-12-12: peers' code-running
prefixes are opened as the next change after P7, simulated in the evaluation job with the head re-checked at completion
("Opening peers' code-running prefixes later (B-858)" below). Until that change lands the pool refuses them.
1. **Charge the measured cost of claims too.** A peer's frame transaction refused after any claim verification,
   direct evaluation or simulation is charged 10 × the wall time the pool spent on it (`System.nanoTime` around
   `admission`, `stateRejection` and `simulationRejection`), with a 1 ms floor. A refusal before any claim (type gate,
   static constraints, prefix shape, caps) is not charged. This differs from go-ethereum, which charges simulation only
   and a fixed amount. Here claims alone reach 51 ms, and a measured charge does not depend on the host.
2. **Decay and ceiling as go-ethereum.** Debt decays one-for-one with the pool's clock. The ceiling is 10 s. Debt is
   kept across disconnects in an LRU of 4,096 peers (the `PeerDebt` sketched under "Gossip as built (P4)").
3. **At the ceiling,** skip `FramePoolAdmission.admission` for the peer's frame transactions. Leave them undelivered,
   so they are neither in `RefusedHashes` nor fetched again from that peer, and let another announcer deliver them.
   Do not disconnect. Other types from the peer are unaffected.
4. **Node-wide debt** at 1/8 of each charge, under the same ceiling, which holds all peers together to about 0.8 of a
   core.
5. **Move the work off the pool actor.** Today `validateAgainstState` runs the claims inside the actor
   (`PendingTransactionsManager.scala:839`), so one response of 256 refused transactions stalls every pool operation
   for about 13 s. Run frame evaluation on a bounded executor and pipe the verdicts back.
6. **Before admitting code-running prefixes from peers,** measure the RocksDB case (3); EXTCODEHASH is fixed (B-869). A fixed
   charge, if the owner prefers one, would be 500 ms at today's costs.

*As built (B-871):* see "Per-peer frame validation debt as built (B-871, 2026-12-12)" below. Items 2-5 are built as
proposed. Item 1 changed: only a claim failure is charged, since direct evaluation now runs before the claims and is
uncharged, and a peer's code-running prefix is refused until B-858 lands. Its 1 ms floor became go-ethereum's 40 ms,
accepted by the owner for now (2026-12-12).

**Finding, live on the devnet now (dormant elsewhere: no shipped config sets Bogotá).** The direct-evaluation path
admitted from peers since P4 has no debt at all. A peer can make the pool verify 32 secp256k1 signatures (51 ms) per
transaction it sends, on the pool actor, for free. Items 1, 2 and 5 close it, whether or not code-running prefixes
are ever admitted from peers.

Limits:
- the container is shared, so p99 and max carry noise;
- the JIT is warm, but a cold node is slower;
- the store is in memory, with no RocksDB;
- the simulation includes the trace callbacks, and block import's untraced interpreter was not measured;
- there are no go-ethereum timings on this host, so the comparison with go-ethereum's 3.4–3.9 ms rests on its own
  comment.

### Open

- **ACDE #251 (2026-12-17):**
  - `SETSELFDELEGATE` at `0xA7` is provisional; `SelfDelegateOpCode.Code` holds it.
  - EIP-8151's pending-limit shares have no numbers, so the numbers are fukuii's policy until the EIP or a client
    sets them (P7: `txPool.frame-signers`, 16 and 4, accepted by the owner 2026-12-12).
  - The canonical paymaster is "this draft"; no client implements its exception.
  - A move to SSZ frame encoding (EIPs PR-12845, declined for devnet-0; reth has a `hegota-ssz-frame` branch) would
    change the tx hash, announcements, wrappers, bodies and receipts together.
- **Stale reference.** EIP-8141's trace rules still name EIP-8298 `SETCODEFROM`, which hegota-devnet-0 replaced with
  EIP-7851; at these pins that clause applies to nothing.
- **Until the devnet publishes genesis:**
  - chain id, network id and the Bogotá timestamp;
  - the fork id;
  - the blob schedule (the per-tx cap);
  - which eth versions peers offer (go-ethereum's branch offers 69-72, no 68).
- **ETC Frames profile.** At a zero base fee every exposure and reservation rule keyed on `max_fee` binds nothing
  (`specs/032-etc-fork-activation-bastion-zero-frames/ecips/frames.md`, § Mempool). ETC's spam price must be decided
  before ETC pools type 0x06.

### Gossip as built (P4, 2026-12-12)

References, go-ethereum `hegota-devnet-0` @ `94a7e8fa45a739957559a82d39a26afea4389969` unless named:
- **Broadcast path.** `eth/handler.go:553-607` (`BroadcastTransactions`): only `BlobTxType` and a transaction over
  `txMaxBroadcastSize` are announce-only; a frame tx takes the generic path, a full `Transactions` broadcast to a subset
  of peers and an announcement to the rest. fukuii announces every type to every peer and never broadcasts in full
  (`notifyPeersOfTransactions`), which the reference accepts: a peer fetches what it is announced.
- **Peers are never dropped for a mempool refusal.** `eth/fetcher/tx_fetcher.go:407-566` (`Enqueue`): a drop for
  `ErrKZGVerificationError` and `ErrSidecarFormatError` only ("Mempool rules may legitimately differ between clients, so
  peers are throttled, never dropped"). `eth/handler_eth.go:119-160`: a blob tx in a broadcast, a duplicate hash in one
  message, and blob sidecar mismatches are errors; nothing frame-specific. fukuii: no frame rejection is in
  `TxAdmission.dropsPeer` (pinned in `FramePoolDirectEvaluationSpec`), so a static violation, a prefix refusal, a failed
  claim, a state refusal and a blob-carrying frame in `PooledTransactions` drop nothing. What drops the peer is
  unchanged: an envelope that does not decode, an announcement its delivery contradicts, a blob-carrying frame in
  `Transactions` (`SignedTransactionsFilterActor`).
- **Not fetched again.** `tx_fetcher.go:62-68, 607-645` (`underpriced` set, 32768 entries, 5 minutes) remembers a hash
  refused as underpriced only. fukuii has no such set for any other type; for a frame tx the pool keeps one (`RefusedHashes`,
  same bounds) for every refusal and every eviction at a head reset, because the EIP asks that "evicted transactions
  are not re-propagated" and a refusal costs a claim verification. Cost: a tx refused for a state that changes within five
  minutes (nonce, balance) is not fetched from a second announcement in that time.
- **Fetch gate.** Nethermind `V68/Eth68ProtocolHandler.cs:292-304` @ `5a0cbab4`: no type-6 hash is requested before the
  fork. fukuii: `TxTypeGate.activeTypes` at the pool's point for the best block (Bogotá on ETH, never ETC); no head, no
  fetch. An announcement cannot say whether a frame tx carries blobs, so a blob-carrying one is refused on arrival
  (`FrameNotYet`, P8) and never served or announced (`frameServable`).
- **Order on the peer path.** The stateless filter (static constraints, before sender recovery), the type gate, then
  `FramePoolAdmission.admission` (prefix, caps, proof claims) BEFORE any account is read, then `stateRejection`, then
  the pool rules (`poolRejection`). Before P4 the batch's accounts were read before the claims. A same-nonce
  replacement from a peer never reaches evaluation: the pending-nonce gate (every type) drops it first.
- **Pre-existing, not changed.** `AnnounceTransactions` (a large `Transactions` batch) announces the stateless-valid txs to
  every peer before admission, for every type. A frame tx is excluded from it (`notifyPeersOfTransactions` announces a
  frame tx only if pooled); the other types still are announced unadmitted.

Per-peer debt, the part not built. go-ethereum charges 40 ms per tx rejected after executing validation code, 5 ms to a
node-wide debt, withholds a peer's frame txs above 10 s, keeps debts across reconnects (`tx_fetcher.go:86-118, 568-605`).
fukuii's `PeerScoringManager` only observes (its class comment: nothing that dials, selects, blacklists or disconnects
reads a score), and no per-peer state exists in the pool. Proposal: a `PeerDebt` (peer id to owed millis, decaying with
the pool's clock, LRU of 4096 peers, kept across disconnects) charged in `refuseFrame` for `FrameClaim` and
`FrameValidation` at a cost measured once leanSPHINCS verification is benchmarked, and read in
`PooledTransactions` to skip `FramePoolAdmission.admission` for a peer above the ceiling and leave its frame txs
undelivered. Until then the cost of a peer's refusals is bounded by the claim caps (32 secp256k1 or 4 leanSPHINCS
verifications a tx), one request in flight per peer and the 256-hash request cap. B-865 measured that bound at 51 ms per
transaction (32 secp256k1 claims), about 13 s per 256-hash response: "What one refused frame transaction costs the
pool" above.

Not verified: no live peer. hegota-devnet-0 publishes no genesis, fork id or bootnodes (T009 gap 1), so announce, fetch and
serve are tested against the pool actor with a probe for the network, never against geth, Besu or Nethermind.

### Prefix simulation as built (P5, 2026-12-12)

Pins: EIP-8141 @ `2a8d5a46` ("Validation Trace Rules", "Banned Opcodes", "Acceptance Algorithm" 6-7, "Revalidation"),
EIP-7851 @ `3e077bf4` ("Public Mempool"), go-ethereum `hegota-devnet-0` @ `94a7e8fa`
(`core/txpool/framepool/simulate.go` `simulate`, `admission.go` `add`, `reset.go`), fixtures
`tests-hegota-devnet@v0.1.0`.

- **Reuse.** `FramePrefixSimulator.simulate` calls `FrameTxExecutor.executePrefix`, which runs `runFrames`, the loop
  `execute` (import, building) runs, with `lastFrame = prefix.end` instead of the last frame, and settles nothing. The
  only addition is a `ValidationPrefixTracer` on the `VM` instance (`ExecutionTracer.onStepStart` / `onCallExit`,
  read-only). The header is the head's with the zero address as coinbase, as framepool's block context. `vm/` is
  unchanged but for the new tracer file; `ledger/FrameTxExecutor.scala` changed only by moving settlement from the end
  of the loop into `execute` (same values, same order) and adding `executePrefix`.
- **Rules, each with framepool's counterpart.** Banned opcodes (`OnOpcode`): GASPRICE, BLOCKHASH, COINBASE, NUMBER,
  PREVRANDAO, GASLIMIT, BASEFEE, BLOBBASEFEE, SLOTNUM, INVALID, SELFDESTRUCT, BALANCE, SELFBALANCE, and SETSELFDELEGATE
  through `SelfDelegateOpCode.bannedInValidationPrefix`; TIMESTAMP only in the expiry frame at `EXPIRY_VERIFIER`
  running the canonical code; GAS only before `*CALL` or in a proof frame; CREATE, CREATE2 and SSTORE refused (no
  deploy frame until P6); SLOAD of the sender only (owner address, so DELEGATECALL counts as the sender); `CALL*` and
  `EXTCODE*` targets (`checkTarget`): the sender, a precompile, or code that is not a `0xef0100`/`0xef0101` indicator;
  a value-bearing CALL/CALLCODE; FRAMEPARAM `0x0a` (gas used) and a nested out-of-gas (`OnExit`), both stricter than
  the EIP, as framepool. Then the loop's own verdict: a VERIFY or proof frame that fails makes the tx invalid
  (`FramePrefixInvalid`), and the prefix must end with execution approved and `payer` = the classified payer. A
  contract verifier's proof frame is decided by running it in the pure context, under the same tracer.
- **Dependency set.** The sender (nonce, balance, code), the payer (balance, code), the code of each prefix frame's
  target and its delegate, the code of every traced target, the emptiness of an EXTCODEHASH target without code, and
  the sender's slots read, each with the value the head held, and the fork rules it ran under. At a new head a pooled
  tx is re-simulated only if one of those values, or the rules (a fork boundary), differs at the new head (a
  reorganisation included). A prefix that called ECRECOVER was re-simulated at every head until P7; since P7 the set
  names each recovered address with its EIP-8151 code class, and the prefix is re-simulated only when a class
  changed ("The EIP-8151 signer limit as built" below). This reads the state, not the block: B-863 would key it on the
  head block's EIP-7928 access list as framepool's `headChanges` does, saving the account reads.
- **Peers.** go-ethereum simulates a peer's prefix and charges the peer 40 ms of debt for each refusal after
  execution (`txpool.ErrValidationExecuted`, `tx_fetcher.go:86-118`). When P5 was built fukuii had no per-peer debt;
  B-871 has built it since, and the owner decided (2026-12-12) to open peers' code-running prefixes next (B-858). Until
  then a peer's frame tx whose prefix runs code is refused before any execution (`FrameNotYet(…, "B-858")`, no peer
  drop, hash in `RefusedHashes`). What a peer can make the pool do is therefore unchanged from P4. What runs EVM code: local
  submission (the RPC caller's own cost, outside the pool actor), a reorganisation's reinjected txs (each was in a
  block), and revalidation of pooled txs whose dependencies changed. A peer's tx pooled by direct evaluation turns
  into a simulated one only if its sender gains code, which takes an authorization signed by the sender's key and
  included on chain; so EVM work at a head is at most one prefix (≤ `MAX_VERIFY_GAS`, 100,000) per pooled frame tx
  whose recorded inputs changed, one frame tx per sender, within the pool size.
- **Corpus** (`EngineApiFramePoolBuildSpec`, v0.1.0): 9,527 single-frame tests, 146 admitted and built to the
  fixture's hash (was 113), 9,381 refused by policy (was 9,414): prefix gas 9,289 (same), unrecognised prefix 80
  (same), not supported yet 3 (was 45; the 3 are blob-carrying, P8), trace violation 9 (new: 8 VERIFY frames that
  `CALL*` a claim-only protocol verifier, "empty nested target"; 1 call to a delegated owner, "delegated nested
  target"). 439 rejected-block frame txs: all refused. 0 wrong.

Not verified: no reference client publishes pool vectors, so the trace vectors are read off the EIP and framepool's
code; no live devnet.

### Paymasters, deploy frames and eviction as built (P6, 2026-12-12)

Pins: EIP-8141 @ `2a8d5a46` ("Paymasters", "Canonical paymaster", "Non-canonical paymaster", "Acceptance Algorithm"
step 8, "Replacement and Eviction", "Revalidation", "Validation Trace Rules" for the deploy frame), go-ethereum
`hegota-devnet-0` @ `94a7e8fa` (`core/txpool/framepool/admission.go` `checkPayer` / `capacityVictims`, `simulate.go`,
`reset.go` `Reset`, `evictheap.go`, `config.go`), fixtures `tests-hegota-devnet@v0.1.0`.

- **Shapes.** `FramePoolAdmission.notYetRejection` refuses only a blob-carrying frame tx (P8). `[deploy, self_verify]`,
  `[only_verify, pay]` and `[deploy, only_verify, pay]` are simulated (`FramePoolAdmission.runsCode` is true for any
  prefix with a deploy or pay frame), so a peer's is refused unsimulated (`FrameNotYet(…, "B-858")`) as in P5: P6
  is local submission and reorganisation only. A `pay` frame to an account without code runs the default code and could
  be evaluated directly; fukuii simulates it too (one path for every paymaster prefix), which costs one prefix run.
- **Deploy frame** (`ValidationPrefixTracer`, `FramePrefixSimulator`). Inside the deploy frame only: CREATE/CREATE2
  whose created address (`onCallEnter`) is `tx.sender`, with zero endowment, and SSTORE to the sender's storage
  (recorded as slot dependencies, as framepool does: SSTORE gas reads the slot). A CREATE makes its creator's nonce a
  dependency (the address is named by it); a CREATE2 creator only within 2^32 of the nonce limit (framepool's
  `creatorNonceMargin`). Refused before the run: a sender that already has code, and a delegated factory (both
  framepool's, stricter than the EIP). After the run the sender must hold code ("deploy installed no sender code"); a
  deploy frame that reverts or halts rolls its creation back, so the same check covers "a frame in the validation
  prefix reverts" for it without reading receipts (`FrameTxExecutor` is unchanged). `SETDELEGATE` (EIP-7819) is not
  an opcode of any fork fukuii runs. The EIP names no canonical factory: any factory is allowed, its code a dependency.
- **Payers** (`FramePoolAdmission.payerRejection`, `PendingTransactionsManager.framePoolAdmits`). Every payer:
  `balance − Σ pending max_fee ≥ max_fee` (the reservation is `max_fee`, "the upper bound of `max_cost` at any base
  fees", for a sender paying for itself too). A `pay` frame whose target has code is a non-canonical paymaster: fewer
  than `MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER` (1) pending txs may use it. A `pay` frame to an empty-code
  account is bound by the reservation alone. The transaction a replacement replaces (same sender) is left out of the
  count and the sum; under another payer it is released only once the replacement is pooled. No canonical paymaster
  is recognised (P9; no client implements the exception), so a canonical paymaster's `pay` frame is traced like any
  other and refused by its storage reads. Reservations are a per-hash map (`framePayerUses`) written when a frame tx is
  pooled and dropped by the cache's removal listener, so every way out (replacement, eviction, inclusion at a
  `HeadReset`, reorganisation) releases it; a reorganisation's reinjected tx meets the same rules and takes it again.
  The payer's account is read at the head: in `validateAgainstState` (peer and reorganisation paths) and in the pool
  actor for a local submission (`localPayerAccount`), a failed read refusing that tx only.
- **At each head** (`revalidateFrameTxs`, then `payerOverflow`): invalid txs leave first; then each payer's pooled
  txs, highest-ranked first, are kept while the sum stays within the payer's balance and, for a payer with code, while
  at most one uses it by a `pay` frame; the rest are evicted (`FramePayerExposure`, `FramePaymasterCap`). framepool's
  `Reset` rebuilds the same way. fukuii re-simulates on any tracked change, a payer's balance included; framepool skips
  the simulation when only a balance moved (same verdict, less work; B-863 territory).
- **Eviction order** (`FramePoolAdmission.evictionOrder`): no expiry deadline ranks above any deadline, a later one
  above a nearer one, then the higher effective tip at the next block's base fee (`ProposerTxSelection.effectiveTip`,
  `BaseFeeCalculator.calcBaseFee(head)`), ties by hash: framepool's `comparePriority` / `compareEviction`.
- **Frame capacity** (`frameCapacityVictims`): pooled frame txs occupy `ceil(size / 32 KiB)` slots, at most 1,024
  slots, and no more than `tx-pool-size`. A newcomer that does not fit evicts the lowest-ranked run that frees enough
  slots, only if it outranks each of them; otherwise it is refused (`FrameCapacityUnderpriced`), as framepool's
  `capacityVictims`. Evicted txs are remembered as refused (not re-fetched, not re-announced).
- **Unpaid build attempts** (`EngineApiService.reportUnpaidFrame`, `PendingTransactionsManager.FrameBuildUnpaid`).
  A payload build that leaves out a frame tx because `FrameTxExecutor.execute` returned `Left` (block execution's
  `invalid frame transaction: …`) tells the pool the tx hash and the parent; the build changes nothing in the pool.
  The pool counts distinct parents per pooled tx and evicts at 3 (`FrameUnpaidBuilds`). The EIP's bound is on
  "consecutive" attempts: a payload build that includes the tx (`EngineApiService.reportPaidFrames` tells
  `FrameBuildPaid` with the frame tx hashes the payload holds, after the build, which it does not change) clears its
  count, so a tx paid in one build and left pending (the payload not used, e.g. under MEV-boost) is not evicted for
  unpaid builds days apart (beacon's review W1, 2026-12-12). Distinct parents stay: an engine_getPayload rebuild on
  the same parent does not spend the bound. A pending-block build (RPC demand) is not counted either way; an unpayable fee (`ProposerTxSelection.payable` false: the base fee above the tx's budget)
  is not an unpaid attempt, since nothing ran.

| Policy number | Value | Source |
|---|---|---|
| `MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER` | 1 | EIP-8141 @ `2a8d5a46` "Mempool", Constants (MUST) |
| Reservation per pending tx | `max_fee` | EIP-8141 "Canonical paymaster" ("the upper bound of `max_cost` at any base fees"), "Replacement and Eviction" (every payer); framepool `precheck` |
| Replacement bump | 10% on `max_fee` and the tip | EIP-8141 "Replacement and Eviction" (conventional default); framepool `DefaultConfig.PriceBump`; unchanged since P3 |
| Frame capacity | 1,024 slots of 32 KiB, capped by `tx-pool-size` | framepool `config.go` `DefaultConfig.GlobalSlots`, `txSlotSize` (policy) |
| Unpaid build attempts before eviction | 3 consecutive payload builds on distinct parents; a payload build that includes the tx resets the count | fukuii policy (EIP: "a bounded number of consecutive block-building attempts", "SHOULD permit more than one attempt"); framepool has no bound |
| CREATE2 creator nonce margin | 2^32 | framepool `creatorNonceMargin` |
| Eviction order | invalid, nearest deadline, lowest effective tip, then hash | EIP-8141 "Replacement and Eviction"; framepool `comparePriority`, `compareEviction` |

EIP and go-ethereum. Validity follows the EIP; where go-ethereum is stricter fukuii follows it (a delegated factory,
a deploy sender with code, a value-bearing creation, the creator's nonce). The bound on unpaid builds follows the EIP;
go-ethereum has none.

**Corpus** (`EngineApiFramePoolBuildSpec`, v0.1.0): unchanged from P5. 9,527 single-frame tests, 146 admitted and
built to the fixture's hash, 9,381 refused by policy: prefix gas 9,289, unrecognised prefix 80, not supported yet 3
(blob-carrying, P8), trace violation 9 (the same 8 "empty nested target" and 1 "delegated nested target"). 439
rejected-block frame txs: all refused. 0 wrong. Nothing moved because under P5 no test reached the deploy or pay
refusal: `classify` runs before it, and every deploy- or pay-shaped prefix in the release either declares more than
`MAX_VERIFY_GAS` / `MAX_VERIFY_STATE_GAS` or is not a recognised shape. The P6 paths are covered by the synthetic
vectors only.

Left: the canonical paymaster exception (P9, only if the EIP keeps it and a client implements it); a peer's
paymaster and deploy prefixes (B-858); the pool's own size bound (`tx-pool-size`, all types, Guava's eviction) can
still evict a frame tx out of the EIP's order when the pool is full of other types. From beacon's review
(2026-12-12), recorded, no code:

- N2: the non-canonical cap counts every pooled transaction whose `pay` frame names the payer, stricter than
  framepool, which counts only uses it flagged `codedPaymaster` when admitted.
- N3: `payerOverflow` evicts the whole tail of a payer's transactions after the first that overflows its balance,
  where a later, smaller `max_fee` might still fit.
- N4: a reorganisation's transactions are checked before the new head's evictions run, so they meet reservations and
  capacity that the evictions are about to release, and can be refused where an order after the evictions would take
  them.
- N5: a payer's own spending that no pending frame transaction reserves (an ordinary transaction, a transfer out)
  can leave a sponsored transaction unpaid at build time; the unpaid-build bound evicts it.
- N7: `evictionRank`'s effective tip ignores the blob base fee until blob-carrying frame transactions are taken (P8).

Fixed after beacon's review (2026-12-12): W1 the unpaid-build count resets on a paid payload build (above); W2 a
reorganisation takes back a frame transaction whose sender has no account at the new head (the empty account, as
local submission reads it; a counterfactual `[deploy, only_verify, pay]` sender has none until its own block), where
it was dropped before any frame rule, uncounted; W3 a reinjected frame transaction that replaces a pooled one is
decided with the pooled one still held, and the pooled one leaves only once the replacement is pooled, so a refused
replacement no longer takes the pooled one with it.

Not verified: no reference client publishes pool vectors; the deploy and paymaster vectors are hand-built from the EIP
and framepool's code, not compared with a client's output; no live devnet.

### Per-peer frame validation debt as built (B-871, 2026-12-12)

Pins: EIP-8141 @ `2a8d5a46` ("Mempool": "Acceptance Algorithm", "Direct Evaluation"); go-ethereum `hegota-devnet-0` @
`94a7e8fa45a739957559a82d39a26afea4389969` (`eth/fetcher/tx_fetcher.go`, `core/txpool/framepool/admission.go`, read
2026-12-12); fixtures `tests-hegota-devnet@v0.1.0`. fukuii from staging `ac20a130` (P1-P6, B-865's subsection, B-869).
Revised the same day after herald's and beacon's review (the coordinator's decisions D1-D6), and again after beacon's
re-review (F1-F5).

**Problem.** Since P4 a peer's frame transaction had its proof claims verified on the pool actor, uncharged. At
`MAX_VERIFY_GAS` that is 32 secp256k1 claims: about 45-50 ms a transaction before B-870 (#2306), and about 23 ms on the B-865
host after it. One unsolicited `Transactions` message of 256 such transactions therefore
held every pool operation for about 12 s before B-870, or about 6 s after it. A `PooledTransactions` reply this
node fetched is held to 128 KiB of announced transactions, about 24 of these. The claims can be replayed: a claim's
message is its proof frame's `data[32:64]` when that word is not zero, so the claims cost their sender nothing to make.

**What runs where now: go-ethereum's order, cheapest first** (`framepool/admission.go:122-133`: classify, precheck,
`verifyProtocolClaims`, precheckState, simulate).

| Step | Where | A refusal is | Charged |
|---|---|---|---|
| a hash already pooled, refused, or queued | actor | skipped | no |
| of the rest, at most `max-queued-per-peer` (256) of one message taken; the others dropped unprocessed (`frameUnprocessed`), left undelivered | actor | not remembered | no |
| the peer (or the node) above the debt ceiling | actor | withheld, left undelivered, not remembered | no |
| the same peer (debtor) has a job of the sender already waiting or running | actor | not queued (`frameSenderQueued`), left undelivered, not remembered | no |
| the pending-nonce gate, tip, type gate, static constraints, prefix shape and caps (`FramePoolAdmission.preClaimAdmission`) | actor | counted, remembered | no |
| the sender's state and direct evaluation of the prefix at the head (`stateRejection`), the B-858 refusal of a prefix that runs code | actor | counted, remembered | no |
| the pool's rules as a dry run (`poolRuleRejection`): replacement, one pending per sender, `AlreadyReserved`, payer exposure, paymaster cap, frame capacity | actor | counted, remembered | no |
| the queue full (count, bytes) or the peer's share full | actor | not queued, left undelivered, not remembered | no |
| a job about to start whose peer (or the node) is now above the ceiling | actor | withheld | no |
| **a claim does not hold, or the verifier throws a non-fatal exception on the tx's bytes (`Verdict.crash`)** | evaluator thread | **refused, counted, remembered** | **yes: `max(charge-floor, charge-factor x elapsed)`** |
| the evaluator could not run it (`Failure`: a fatal error, a ticker that threw, an executor that refused the task) | actor, at the verdict | logged at ERROR, dropped, not remembered | no |
| `Failure` whose cause is a `StackOverflowError` | actor, at the verdict | logged at ERROR, dropped, **remembered** (not counted) | no |
| at the verdict: the tx pooled or refused meanwhile | actor | dropped | no |
| at the verdict: the head's claim rules differ, or type 0x06 is not active there (stale) | actor | dropped, not remembered, fetchable again | no |
| at the verdict: every rule again at the head it holds then (`admit` with the claims marked verified) | actor | counted, remembered as on every path | no |
| admitted | actor | pooled, announced | no |

Direct evaluation runs before the claims without loss of soundness. The default code's approval reads which claims
the proof frames assert (`FrameTransaction.proofClaims` collects them unverified), never whether they hold. A refusal
there is right whatever the claims turn out to be. An approval is acted on only after the claims are verified, and
`admit` then applies every rule again.

The head every step reads is the best block's header (`frameHead()`, as `validateAgainstState` reads it), for the
queue, the stale check and `admit`.

**Policy, every number in `txPool.frame-evaluation`.** Accepted by the owner for now (2026-12-12).

| Knob | Default | Source |
|---|---|---|
| `debt-ceiling` | 10 s | go-ethereum `frameDebtCeiling`, `tx_fetcher.go:103` |
| `max-debtors` | 4,096 | go-ethereum `maxFrameDebtors`, `tx_fetcher.go:109` (LRU at `:315`) |
| `node-share` | 0.125 | go-ethereum `frameNodeRejectThrottle = frameRejectThrottle / 8`, `tx_fetcher.go:118`, applied at `:578` |
| `charge-floor` | 40 ms | the number of go-ethereum's `frameRejectThrottle` (`tx_fetcher.go:92`), not the same charge: go-ethereum charges it flat for a rejection after a prefix simulation and charges claims nothing. **fukuii policy, accepted by the owner for now**: B-865 proposed 1 ms |
| `charge-factor` | 10 | **fukuii policy, accepted by the owner for now** (B-865 proposal). go-ethereum charges no measured time. `0` charges the floor alone |
| `parallelism` | 1 | **fukuii policy, accepted by the owner for now**. go-ethereum has no queue: it evaluates on the delivering peer's goroutine |
| `max-queued` | 1,024 | **fukuii policy, accepted by the owner for now** |
| `max-queued-bytes` | 16 MiB | **fukuii policy, accepted by the owner for now** |
| `max-queued-per-peer` | 256 | **fukuii policy, accepted by the owner for now**: one full reply (`MaxTxRetrievals`), and the most frame txs of one message taken |

**Decisions, and where they differ from go-ethereum.**
- **Only a claim failure is charged.** go-ethereum charges claims nothing; it charges only a rejection reached after its
  simulation (`admission.go:186`, `rejected` at `:222-227`). fukuii charges a claim that does not hold (and a verifier
  that throws on the bytes), because claim verification is the one expensive step a peer can make it do: it runs no EVM
  for a peer's transaction (B-858). Everything before the claims is microseconds and is not charged. A refusal at the
  verdict, once the claims held, is not charged either: the head or the pool moved while the transaction waited, or the
  rule is the pool's own.
- **The charge is measured:** `max(charge-floor, charge-factor x the verification's wall time)`, timed with
  `System.nanoTime` on the evaluator thread. go-ethereum charges a flat 40 ms; fukuii uses that 40 ms as the least
  charge. In tests the evaluator's ticker is injected, so the charge is a number the test chose.
- **Accepted transactions are not charged**, as in go-ethereum (`rejected` leaves an accepted or already-known tx
  unmarked). Charging them would throttle the peers that relay the most valid frame transactions.
- **Withholding**, as go-ethereum's (`tx_fetcher.go:451-464`): above the ceiling (peer or node), a delivered frame tx
  is neither verified nor refused. It is left out of the peer's delivery (`PendingAnnouncements.delivered`), so its
  other announcers are asked. fukuii checks again when a queued job is about to start, so the ceiling is exceeded by
  at most `parallelism` verifications.
- **One job per sender, per peer.** A debtor with a job of a sender waiting or running gets no second job of that
  sender queued, so one peer cannot buy k verifications for the one pool slot a sender may hold. The rule is keyed by
  debtor, as the queue share is. A global rule (round 2) let any peer make this node drop someone else's frame tx
  (beacon's re-review). The peer queued a tx naming victim V as sender with claims that fail but pass every check
  before them, since V's nonce, balance and an asserted claim of V are public. While it waited, V's real tx from any
  other peer was turned away, undelivered and unremembered, and lost here if no other announcer was left. Now V's
  real tx from another peer is queued, and a griefer blocks only its own deliveries; its bogus tx is charged when its
  claim fails.
  - **Residual:** n peers can buy n verifications for one sender's slot, bounded by the number of peers and each
    one's queue share, and each one that fails is charged to its peer. Of two valid txs of one sender at one nonce
    from two peers, the first verdict pools; the second is dropped at its verdict by the pending-nonce gate,
    uncounted and uncharged.
  - **Replacement:** a replacement the same peer sends while its original waits is not queued, not remembered, and a
    later announcement brings it back if the original is refused. Once the original is pooled, a peer's same-nonce
    replacement almost never reaches the pool's rules, because the pending-nonce gate of `validateAgainstState` drops
    it uncounted, as before B-871. The exception is a pool that still holds a stale frame tx while the best block on
    disk is ahead of the `HeadReset` it has processed: then `ReplaceUnderpriced`, `FrameSenderPending` and
    `AlreadyReserved` can be reached from a peer (uncharged, remembered). Otherwise only a local submission replaces a
    pooled frame transaction.
- **Per-message cap.** At most `max-queued-per-peer` frame txs of one message are taken on the actor, counted after
  the hashes already pooled, refused or queued are skipped (O(1) each), so that a message opening with known hashes
  does not push its new ones past the cap. A fetched reply
  never holds more (a request asks for at most 256 hashes, and the 128 KiB cap holds it to about 24 of these). The cap
  bounds an unsolicited `Transactions` broadcast. No new knob. The dropped hashes are left undelivered, which for a
  broadcast changes nothing: a hash that was also announced stays tracked, and its announcers are asked.
- **Disconnect.** `FrameEvaluationQueue.removePeer` drops the waiting jobs of the connection (by peer id, not debtor)
  on `PeerDisconnected`; its running jobs finish and are decided as usual. Its debt stays with its node id.
- **The executor never keeps a slot.** `FrameClaimEvaluator.onExecutor` runs a `Promise` through `ec.execute`. A
  non-fatal throwable from the verifier is a crash verdict, and any other throwable fails the promise and is rethrown
  to the thread's handler. The whole task body, the ticker included, sits inside one `try`, and a `finally` fails the
  promise if it is still incomplete on any exit, so a throwable while the crash verdict is built cannot leave the slot
  taken (beacon's re-review). `Future.apply` would leave the promise incomplete on a fatal throwable, because scala-library 3.9.0's
  `Promise.Transformation.handleFailure` completes it only for `NonFatal` and `InterruptedException` (read in its
  bytecode). The pool shuts its own executor down at `PostStop` and at `PreRestart`, and makes it at the first peer
  frame transaction that reaches the queue, so where type 0x06 is not active it is never made.
- **A fatal error is not replayable for free.** A `Failure` is never charged: the fault may be the node's. It is not
  remembered either, so the tx can be fetched again, except when its cause (an `ExecutionException` unwrapped) is a
  `StackOverflowError`, the one fatal error crafted bytes could plausibly cause every time. Then the hash is
  remembered as refused, uncharged. Read against the code, no protocol verifier recurses on depth the input controls.
  `Verifier` holds secp256k1 and leanSPHINCS only (P-256 was removed at `2a8d5a46`).
  - secp256k1 takes exactly 129 bytes, and recovery is fixed-width scalar arithmetic in BouncyCastle
    (`ECAlgorithms.sumOfTwoMultiplies`).
  - leanSPHINCS takes exactly 5,746 bytes, and its verifier is `while` loops bounded by the parameter set (`climb`,
    the WOTS chains, three layers).
  - `claimRejection` walks the proof frames with an iterator.
- **`ClaimRules` holds exactly what `claimRejection` reads:** the warm-access cost. A fork that changes the protocol
  verifiers, their gas, or anything else `claimRejection` reads must add it there, or a verdict from before that fork
  would not be seen as stale. With the shipped forks the only stale verdict that can occur is across the type gate:
  `G_warm_storage_read` is 100 at both Amsterdam and Bogotá.
- **Debt is keyed by node id** (`Peer.nodeId`), so it outlives a disconnect and a reconnection from another port. A
  message handled before the pool has seen the peer's handshake, or after its disconnect, is charged to the connection
  id (the remote address), a debtor of its own. Both orderings are rare, and the cost is a debt split in two, not lost.
- **No disconnect, no blacklist** for debt, as go-ethereum ("Peers are never dropped").
- **Announcements from a withheld peer are not tracked.** In `requestUnknownAnnouncedHashes` a type-6 hash is not
  tracked from a peer above the ceiling (or while the node is), nor while it is queued or under verification.
  go-ethereum's fetcher tracks every announcement (`Notify` reads no debt) and withholds at delivery only. This is a
  deliberate difference: fetching an announced hash is optional, so the wire behaviour stays legal (herald's review).
  It saves this node a request whose reply it would withhold.
- **Not adopted:** go-ethereum's `maxFrameThrottleChunk` (2 s, `:97`) and its 200 ms delay when more than a quarter
  of a batch is refused (`:531-538`). Both sleep the delivering peer's goroutine. fukuii's pool actor serves every
  peer and cannot sleep for one, and its debt decays on the clock either way. `addTxsBatchSize` (128, `:79`) has no
  counterpart: the debt is checked per transaction.

**Differences from the single-step path before B-871** (N3). The peer path now decides in two steps: the checks before
the claims at intake, and `admit` at the verdict.
- *A legacy tx at nonce n+1 and a frame tx at nonce n from one sender, in one message.* Before, both were checked
  together and the frame tx was pooled first. Now the frame tx is queued and the legacy tx is pooled at once, which
  moves the sender's pending nonce past n. At the verdict, the pending-nonce gate drops the frame tx, uncounted,
  unremembered and uncharged. Deliberate: only one sender that sends both types is affected, and the legacy pool
  reserves the sender either way (`AlreadyReserved`).
- *Two frame txs of one sender at the same nonce, in one message.* Before, the pool's replacement rule chose between
  them. Now the first is queued and the second is not (one job per sender per peer), unremembered. It can come back
  from a later announcement if the first is refused.
- *Two frame txs of one sender at the same nonce, from two peers.* Both are queued. The first verdict pools its tx;
  the second is dropped at its verdict by the pending-nonce gate, uncounted and uncharged. Before, the second was
  dropped the same way at intake.
- *The broadcast path skips hashes in `RefusedHashes`*, as the fetch side does: a refused frame tx is not looked at
  again from any peer until it ages out. Intended.

**Not moved off the actor, and why.**
- **Head revalidation (`revalidateFrameTxs`).** Claims are not verified again there. Direct evaluation is account
  reads, about 55 µs for the 32-claim transaction in B-865, for at most the pool's frame capacity (1,024 slots). A
  prefix is simulated only when it runs code. Today such a prefix enters only through local RPC and reorganisation,
  and is simulated only when its dependency set changed. Moving this off the actor would split the head reset, which
  is one step of the pool so that no other message sees half of it. Once peers' code-running prefixes are admitted
  (B-858), its simulation should move too.
- **Reorganisation reinjection** (`HeadReset`, `fromPeer = false`). The transactions come from blocks, so their claims
  were paid for in gas. They are part of the same one-step reset, bounded by the gas of the blocks moved off.
- **Local RPC.** `TxAdmission.validateLocal` verifies claims and simulates in `EthTxService.admitAtHead`, on the RPC
  caller's thread, never on the pool actor. `SubmitLocalTransaction` applies only the pool's rules. It is neither
  charged nor withheld.
- **The checks before the claims.** They are uncharged and run on the actor for every frame tx a peer sends, up to
  256 a message. Measured informally on this container (warm, in-memory state, not a benchmark), one 256-tx broadcast
  took the actor 50-90 ms in the first revision, before direct evaluation moved ahead of the queue; that adds about
  55 µs a transaction (B-865), about 14 ms for 256. Not re-measured. The pool rules' dry run computes the frame
  capacity over the pooled frame transactions for each candidate (O(pool) per candidate, beacon's N5); it stays as it
  is, bounded by the 1,024 frame slots. **Open follow-up:** charge, or rate-limit per peer, the cheap refusals too, should a peer
  find a refusal before the claims that costs more than that (the coordinator files the backlog item).

**Opening peers' code-running prefixes later (B-858), the change it needs.** In the evaluation job, after the claims:
read the sender's account at the head (in a `ReadScope`) and run `FramePoolAdmission.simulationRejection`, returning
its dependency set with the verdict. At completion, require the head the job simulated at to still be the pool's
head; otherwise run it once more, then drop it, as go-ethereum's `admitAttempts = 2` does. Then record the dependency
set and drop the `fromPeer` refusal in `frameSimulationRejection`. The charge would then cover a simulation that
refuses, as go-ethereum's does. Before that, measure the RocksDB case (B-865, "The scratch world").

**The B-865 case, in numbers** (`FramePoolPeerDebtSpec`, clock held still). Each figure is labelled by build: "before
B-870" is about 45 ms per 32-claim transaction (the ticker's figure in the spec); "after B-870" (#2306, in staging
since 2026-12-12) is about 23 ms (B-865 host).
- *256 txs of 32 replayed claims with no claim of the sender*, one `Transactions` message: all 256 are refused on the
  actor by direct evaluation (`FrameValidation`). No claim is verified and nothing is charged. This was B-865's flood;
  it now costs the node only the checks before the claims.
- *256 txs whose 32nd claim fails*, each from a funded sender of its own with its own claim first (one job per sender
  per peer forces distinct senders on one peer): each refusal is charged 10 x the verification time.
  - Before B-870: 450 ms a refusal. 23 are verified and refused (`FrameClaim`; 23 x 450 ms = 10.35 s, past the 10 s
    ceiling), and the other 233 are withheld. On a running clock the debt decays 45 ms during each verification, so
    about 25 are verified (about 1.1 s of one evaluator thread).
  - After B-870: 230 ms a refusal. 44 are verified (44 x 230 ms = 10.12 s), 212 withheld; on a running clock about 49
    (about 1.1 s).
  - Sustained, either build: one verification per 10 x its own time, a tenth of a core per peer. The node's share,
    1/8 of each charge under the same ceiling, holds all peers together to about 0.8 of a core.
- A `PooledTransactions` reply this node fetched holds at most about 24 of these (128 KiB); the 256 case is an
  unsolicited broadcast.

Not verified: no live peer and no devnet; the actor's cost for the checks before the claims is an informal
measurement, not a benchmark; go-ethereum's debt was read, not run against fukuii.

### The EIP-8151 signer limit as built (P7, 2026-12-12)

Pins: EIP-8151 @ `78597b809ff30dec636687e60885710b3d227972` ("Public Mempool", "Signer Dependencies", "Pending
Transaction Limit", "Canonical Paymaster Signer"), EIP-8141 @ `2a8d5a46` ("Mempool", "Pure Context", "Protocol
Verifiers"), go-ethereum `hegota-devnet-0` @ `94a7e8fa45a739957559a82d39a26afea4389969` (`core/txpool/framepool/
simulate.go`, `reset.go`, `config.go`, `prefix.go`, read 2026-12-12), fixtures `tests-hegota-devnet@v0.1.0`.

**What the EIP asks** (line numbers of `eip-8151.md` at the pin):
- l.89: "These rules apply only to public mempool validation of EIP-8141 frame transactions. They do not affect
  consensus."
- l.93: two code classes, "permitted (empty code or an EIP-7702 delegation indicator) or rejected (any other code,
  including an ECDSA-disabled delegation `0xef0101`)"; "A vouch adds no dependency"; "Moving between empty code and an
  EIP-7702 delegation indicator does not change the class."
- l.97: "a node should record each address whose raw code `ecRecover` reads, together with its code class, as a signer
  dependency of the transaction. `tx.sender` is the exception".
- l.99: "A node should revalidate a transaction when the code class of one of its signer dependencies at the new head
  differs from the recorded class. This applies in either direction, including after a reorg. A block that touches the
  address but leaves its class unchanged does not require revalidation. A node that skips those revalidations should
  keep signer dependencies apart from other code dependencies on the same address."
- l.103-106: "A node should limit how many pending transactions may depend on any one recovered address ... The limit
  is split in two by the digest passed to `ecRecover`": the canonical signature hash "counts against a reserved share;
  recoveries over other digests cannot use it"; any other digest "counts against a separate, smaller share. When this
  share is full, nodes may keep the transactions with the highest fees."
- l.110: "The split covers every recovery in the validation prefix, including those in a `deploy` frame or a `pay`
  frame. Recoveries in a `pay` frame ... are counted apart from recoveries in other frames, with the same split, and
  within each share they count once per paymaster, not once per transaction."
- l.114: a canonical paymaster handled without tracing "should add the paymaster's signer to the transaction's signer
  dependencies explicitly".

The section's verbs are "should", and the split itself is stated without one ("The limit is split in two"). The
policy table above classes the split as MUST in effect: without it, anyone who knows a public key can fill the limit
for that key's address (l.108).

**What go-ethereum does at the pin.** Its `codeReads` state wrapper (`simulate.go:66-78`) records every account whose
code the EVM reads, the address ECRECOVER recovers among them, as a plain code dependency: any code change of that
address (by block access list, `reset.go` `headChanges`) re-simulates the prefix, even one that keeps the class. It
has no signer class, no per-signer count and no split (`config.go`, `prefix.go`: the only pending caps are
`MaxPendingTxsUsingNonCanonicalPaymaster` and the 1,024 slots). It ignores the sender exception (the sender is a code
dependency anyway). So the limit and its numbers have no reference client to compare with.

**Superseded (B-1033, 2026-12-19).** ethereum/EIPs#12967 (merged 2026-12-17, master a6ff8bb46c) removed the digest
split, the per-paymaster `pay` tallies and the canonical paymaster signer rule: "A node should limit how many pending
transactions may depend on any one recovered address ... When the limit is full, nodes may keep the transactions with
the highest fees". fukuii now has one tally per address in transactions (`txPool.frame-signers.limit`, 16), a full
tally giving up its lowest transaction to a newcomer that outranks it; `FramePrefixSimulator` no longer compares the
`ecRecover` input with the signature hash. The text below describes the code before that change.

**What fukuii does.**

| Rule | fukuii |
|---|---|
| Record each recovered address (l.97) | `ValidationPrefixTracer.ecRecoverCalls`: every sub-call to `0x01` that returned without error, by any call opcode at any depth, from `onCallEnter`/`onCallExit` (the VM pairs them in a `finally`; `to` is the code address for DELEGATECALL and CALLCODE too). `FramePrefixSimulator.dependencies` takes the 32-byte output as the address, or, for an empty output, the precompile's own recovery of the input again (a rejected class without a vouch, or a failed recovery). Only under `eip8151Enabled` |
| `tx.sender` excluded (l.97) | Filtered out; the sender's code is in `accounts` with every field |
| Class, two values (l.93) | `FramePrefixSimulator.CodeClass.of`: empty or `SetCodeTransaction.isDelegation` (exactly 23 bytes `0xef0100 ‖ address`) is permitted, anything else rejected; the precompile's own test. Read at the head: the prefix can change no code but the sender's |
| Revalidate on a class change, either way; not on a touch (l.99) | `Dependencies.unchangedIn` compares each signer's class at the new head; `signers` is apart from `accounts`, so an address that is also a call target keeps its code hash tracked |
| The set is complete | Every way a prefix reaches ECRECOVER: a sub-call from any frame's code (traced); a proof frame (its pure context halts a STATICCALL to `0x01`, and a precompile as a proof frame's target never holds its claim); a prefix frame whose own target is `0x01` (no APPROVE runs, so the prefix fails; `always` re-simulates it at every head should one ever pass); `SECP256K1_VERIFIER` claims are native and read no state (8141 l.1437: "Claims at SECP256K1_VERIFIER are not affected"), so they are not signer dependencies. Hence the "every head" rule is dropped |
| The split (l.103-106) | `FrameSignerLimit`: per address, a signature-hash tally and an other-digest tally, separate, so neither can take the other's room. The digest is the input's first word compared with `FrameTransaction.signatureHash(tx)` (`TXPARAM(0x08)`) |
| Pay frames, per paymaster (l.110) | Two more tallies per address, same limits, whose unit is the paymaster: a second transaction of the same paymaster takes no new room. With no canonical paymaster (P9) a coded paymaster holds one pending transaction, so a unit is one transaction today |
| "may keep the highest fees" (l.106) | At admission a full other-digest tally gives up its lowest unit (the EIP-8141 eviction order: nearest expiry, then lowest effective tip) to a newcomer that ranks strictly above it; a full signature-hash tally refuses (only the key holder fills it). An admission is all or nothing: a later tally that refuses drops the victims an earlier one chose. At each head the tallies are rebuilt highest-ranked first, and the rest evicted; on equal rank a transaction that held all its uses before the head goes ahead of one that gained a use by re-simulation, and only then the hash decides, so a re-simulated transaction cannot displace an equal-ranked incumbent by its hash |
| Canonical paymaster's signer (l.114) | Not built: no canonical paymaster is recognised (P9). A coded paymaster's `pay` frame is traced, so its ECRECOVER is seen |
| Release | `frameSignerUses` and the dependency set (`frameDependencies`) are dropped by the cache's removal listener (mined, replaced, evicted, expired, reorganised away, capacity), as `framePayerUses` is. A local submission's set is kept only once the transaction is pooled, and a reinjected transaction's set, written by its simulation, is dropped when a later rule refuses it; a sweep at every head, one with no frame transaction pooled included, drops any set whose transaction is not pooled |

Where it is applied: `PendingTransactionsManager.framePoolAdmits`, the one point local submission
(`SubmitLocalTransaction`, which now carries the dependency set `TxAdmission.admitLocal` recorded) and a
reorganisation's reinjection (`poolRuleRejection`) both reach; refusals are `Rejection.FrameSignerCap(signer, share,
limit)`, not in `dropsPeer`. A peer's prefix that runs code is refused before it, until B-858 lands. B-858 is to
simulate it in the evaluator job and re-check the head at completion; the peer path already reaches
`poolRuleRejection`, which reads the signers from `frameDependencies` for a prefix that runs code, so B-858 must record
the evaluator's dependency set there before `admit`. Nothing else changes for peers.

The order inside one admission is: the payer's exposure, then the signer limit, then the frame capacity. The payer
check counts the reservations of transactions the signer limit or the capacity is about to evict, and the capacity
counts the signer limit's victims as leaving (their room is not freed twice). Counting reservations about to leave is
conservative: it can refuse a newcomer its payer could afford once the victims are gone, and never admits one the payer
cannot cover. Left as built.

The split has one consequence a key holder should know: a transaction whose prefix recovers the same signer over its
signature hash and over another digest holds a unit in both tallies, and can be displaced through its other-digest use
by a higher-ranked stranger, though its signature-hash use sits in the reserved share. That follows from the split
(l.103-106), which counts each recovery in its own tally; a reading that exempted such a transaction would let anyone
who holds one key-holder transaction shelter other-digest uses in the reserved share.

**Policy: `txPool.frame-signers`, FUKUII POLICY, accepted by the owner (2026-12-12).**

| Knob | Default | Source |
|---|---|---|
| `sig-hash-share` | 16 | fukuii's: EIP-8151 has no number and go-ethereum no such limit. A key that co-signs for many accounts (a guardian, a 2-of-2 service) keeps 16 in flight. Cost below |
| `other-digest-share` | 4 | fukuii's: must be smaller (the config refuses otherwise), since anyone who knows the public key can fill it; above it a newcomer must outrank the lowest it displaces |

**What a class change costs, plainly.** Each address has four tallies (signature hash, other digest, and the same two
in `pay` frames), so one class change of one address can re-simulate up to 16 + 4 + 16 + 4 = 40 prefixes, each within
`MAX_VERIFY_GAS`: about 3 ms per 100,000 gas here, 48 ms in the ECRECOVER-heavy worst case (B-865), so up to about
1.9 s, on the pool actor, at the head that changed it. The shares bound one address, not one block: a block can change
the class of many recovered addresses (each account that sets an EIP-7851 `0xef0101` indicator, in its own
transaction; a reorganisation that takes such blocks back), and each pooled frame transaction is re-simulated at most
once per head, so the bound per head is the pool's frame capacity, not the shares (1,024 slots; at 48 ms each, tens of
seconds on the actor in the worst case). An EIP-7702 delegation does not count here: it keeps the class permitted
(l.93), so adopting one re-simulates nothing. This is an input to B-858: move the head's re-simulation off the pool
actor (into the evaluator job B-858 opens for peers), or bound the re-simulations per head.

**Decisions to confirm.**
- *Pay tallies have the same limits as the others.* "counted apart ... with the same split" (l.110) is read as two more
  tallies under the same two numbers. A reading where pay recoveries share the other tallies' room would change one
  line (`FrameSignerLimit.tally`).
- *Displacement in the other-digest share only.* The EIP allows keeping the highest fees there; the reserved share
  refuses, since its holder controls it.
- *Local transactions are counted like any other.* go-ethereum exempts nothing here (it has no limit); a local
  submission is refused with the same reason.

**Not verified.** No client implements the limit, and no client publishes pool vectors, so the expectations are read
off the EIP text. No live devnet. The vouch path has a vector of fukuii's own (`FramePrefixSimulatorSpec`, "a vouch":
the signer's code writes its vouch slot in the deploy frame, the only prefix frame that is not static, and the recovery
is recorded with the rejected class), not one from the EIP or a client.

