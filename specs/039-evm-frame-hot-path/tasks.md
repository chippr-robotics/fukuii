# Tasks: EVM Interpreter Hot Path — Live Program Counter and Gas, Then 64-bit Gas

> Closed 2026-12-25 as Done; boxes below are as they were at closure. T018 (SC-006, reported, not a gate) is open and carried by B-1187.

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
- [x] T017 [US1] Changelog fragment, PR into `staging`, merge on green CI
- [ ] T018 [US1] Ask the node-testing session for a real-block import comparison; record it on B-1164 (SC-006) — asked; nothing reported by closure, carried by B-1187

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

## Phase 6: Slice S3 — constant costs in 64-bit (narrowed; research.md R-10)

- [x] T026 [US3] Go/no-go for S3 on a profile and a spike taken after S2: no-go for `FeeSchedule` fields, cost sums with saturation and precompile pricing in 64-bit; go for the constant cost of a stack-only instruction, after impact analyses by `forge` and `beacon` (research.md R-10)
- [x] T026a [US3] New digest rows before the change (58 rows, table at 6,070; the tier boundary rows existed), on the unchanged interpreter (`beacon`): Bogotá pure context with eligible instructions (forbidden ones halt, also with too little gas; a permitted program completes); on all fifteen chains underflow and overflow at zero gas, a frame starting at −1, and each cost tier at gas = cost and cost − 1
- [x] T026b [US3] The table (`EvmConfig`, lazy, from `opCodeFor` and the config's fee schedule; a cost outside 0..2^63−1 is absent), the guarded fast path in `OpCode.execute`, a separately named `Long` mutator called only by `StackOnlyOp`; ratchets extended (`LivePcGasRatchetSpec`, `FrameGasSpec`, `StackOnlyTransitionSpec`)
- [x] T026c [US3] A/B on the built form first: drop the slice if the `loopMul` median gains under 10%; `Call50000` and the small-block storage fixture within 5% (SC-002)
- [x] T026d [US3] Tests: literal cost per byte and the eligible set by name on all fifteen chains; a synthetic fee schedule, also after `copy`, with one cost above 2^63−1; boundary rows (cost − 1, cost, cost + 1, 0, −1, Long.MinValue, Long.MaxValue) for every eligible instruction; an eligible instruction under a config whose table lacks it; `baseGas` declared by `OpCode` for each (reflection)
- [x] T027 [US3] Mutation evidence (table from a fixed schedule; table kept across `copy`; `cost >= 0` removed; no affordability check; EXP or SLOAD in the table; fast path before the stack checks, before the pure-context check; gas charged or `pc` advanced before the stack effect); gates of FR-014; reviews (`beacon`, `forge`); changelog; PR; merge

## Phase 7: Close

- [x] T028 Spec header to `Done` or `Parked` with evidence; index regenerated; B-1164 done; follow-ups for D3 and D4 only if a profile asks for them

## Dependencies & Execution Order

S0 before S1 before T019 before S2 before S3. Within S1: T008 to T010 together (one compile unit of meaning), then
T011 to T014 in parallel, then T015 to T017. Only one sbt runs at a time in a cloud session.
