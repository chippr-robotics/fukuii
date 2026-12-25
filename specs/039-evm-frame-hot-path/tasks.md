# Tasks: EVM Interpreter Hot Path — Live Program Counter and Gas, Then 64-bit Gas

**Input**: `specs/039-evm-frame-hot-path/` (spec.md, plan.md, research.md, contracts/live-pc-gas.md)

**Backlog**: B-1164

## Format: `[ID] [P?] [Story] Description`

## Phase 1: Setup

- [x] T001 Impact analysis by `beacon` (ETH) and `forge` (ETC) before the spec (2026-12-25)
- [x] T002 Baseline A/B measurement on staging `6f3b4d13` and the S1 spike (research.md R-2)
- [x] T003 Spec, plan, research, contract, checklist

## Phase 2: Slice S0 — the oracle (User Story 2) 🎯 first PR

- [x] T004 [US2] `StepDigestGoldenSpec` and its table: the `ExecPathEquivalenceSpec` corpus on every chain, a Stinger era, halting rows for every in-place instruction, overflow rows (FR-001, FR-002) — `forge`
- [x] T005 [US2] ETH rows: Amsterdam state-gas shortfall and refill, block-access recording at an out-of-gas, 7702-delegated targets, the Amsterdam opcodes — `beacon`
- [x] T006 [US2] Mutation evidence: at least three deliberate defects each fail named rows; `src/main` restored
- [x] T007 [US2] `formatCheck`, changelog fragment, spec index regenerated, PR into `staging`, merge on green CI

## Phase 3: Slice S1 — live `pc` and gas (User Story 1)

- [x] T008 [US1] `ProgramState`: `var pc`, `var gas`, `advanceInPlace`, `jumpInPlace`; remove `stepAndSpendGas`, `jumpAndSpendGas` in src/main/scala/com/chipprbots/ethereum/vm/ProgramState.scala
- [x] T009 [US1] Call sites in `StackOnlyOp`, JUMP, JUMPI, `ImmediateStackOp` in src/main/scala/com/chipprbots/ethereum/vm/OpCode.scala
- [x] T010 [US1] Watched loop reads `pc` and gas before `execute` in src/main/scala/com/chipprbots/ethereum/vm/VM.scala
- [x] T011 [P] [US1] `LivePcGasRatchetSpec`: setters referenced only by `ProgramState`'s two mutators; no tracer field holds a state (FR-005, FR-007)
- [x] T012 [P] [US1] `InPlaceInstructionSpec` (FR-004, FR-006, FR-008, SC-004)
- [x] T013 [US1] `StackOnlyTransitionSpec`, `Push0Spec`, `WordStackAllocationSpec`: copy before comparing
- [x] T014 [P] [US1] Amend spec 021 `data-model.md` §7 and `contracts/word-stack.md` §4–§5, and `.claude/agent-protocols/evm-hot-path.md` (FR-010)
- [x] T015 [US1] Gates of plan.md on the exact commit; A/B benchmark (SC-001, SC-002)
- [x] T016 [US1] Review by `beacon` and `forge`; changes they require
- [ ] T017 [US1] Changelog fragment, PR into `staging`, merge on green CI
- [ ] T018 [US1] Ask the node-testing session for a real-block import comparison; record it on B-1164 (SC-006)

## Phase 4: Go/no-go for 64-bit gas

- [x] T019 Spike signed 64-bit frame gas on top of S1; A/B on arithmetic and call-heavy fixtures; recorded on B-1164 and in research.md R-8 (no storage-heavy fixture runs in the harness yet: T025)
- [x] T020 Not parked: `loopMul` improved by 21% to 36%

## Phase 5: Slice S2 — 64-bit frame gas (User Story 3)

- [x] T021 [US3] S2 planned after T019 and both impact analyses: frame gas only, costs stay `BigInt` (FR-011 as amended, contracts/live-pc-gas.md §7)
- [x] T022 [US3] B-1174 first (#2510): `engine_newPayload` rejects a gas limit above 2^63−1 (own PR, `beacon`)
- [x] T022a [US3] New digest rows before the change (53 rows, table at 6,012), recorded on the unchanged interpreter: Amsterdam at top gas with an empty reservoir (child state gas merged; refilled); Bogotá APPROVE halting with memory expansion
- [x] T023 [US3] `ProgramState.gas` as `Long`; the checked conversion and its boundary tests; allocation-free comparison in `OpCode.execute`; `VmTracer`'s cost widened; test generators from 2^256−1 to 2^63−1; ratchet: no bare `.toLong` on gas in `ProgramState`, no `Long` `*` or `/` on `state.gas` in `vm/`
- [x] T024 [US3] RPC gas clamp in `CallTxBuilder.callGas` and `estimateGasCeiling` (FR-012), with tests at 2^63−1, 2^63 and 2^64−1 asserting used gas — with `conduit`
- [x] T025 [US3] Mutation evidence (checked add in `spendGas`; bare `.toLong` in the comparison; pre-EIP-150 request truncated; 63/64 in `Long`: each fails a named row); gates incl. `EvmStackSizeSpec`, the Hegotá fixtures and a storage A/B; reviews (`beacon`, `forge`, `conduit`, `watchword`); changelog; PR; merge (research.md R-9)

## Phase 6: Slice S3 — 64-bit fee constants and precompile gas

- [ ] T026 [US3] Go/no-go for S3 on a profile taken after S2; if go: `FeeSchedule` fields, cost sums with saturation and precompile pricing in 64-bit, values unchanged
- [ ] T027 [US3] Gates, reviews, changelog, PR, merge

## Phase 7: Close

- [ ] T028 Spec header to `Done` or `Parked` with evidence; index regenerated; B-1164 done; follow-ups for D3 and D4 only if a profile asks for them

## Dependencies & Execution Order

S0 before S1 before T019 before S2 before S3. Within S1: T008 to T010 together (one compile unit of meaning), then
T011 to T014 in parallel, then T015 to T017. Only one sbt runs at a time in a cloud session.
