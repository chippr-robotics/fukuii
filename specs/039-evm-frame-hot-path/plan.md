# Implementation Plan: EVM Interpreter Hot Path — Live Program Counter and Gas, Then 64-bit Gas

**Branch**: one per slice | **Date**: 2026-12-25 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `specs/039-evm-frame-hot-path/spec.md`

## Summary

Stop building a `ProgramState` for instructions that only change the stack: `pc` and `gas` become live members of the
frame's state, as the stack and memory already are, and those instructions assign them (S1). Then move frame gas and
gas costs from `BigInt` to signed 64-bit with saturating arithmetic (S2, S3), if a measurement after S1 says it pays.
Before either, record the present interpreter's per-step behaviour as checked-in digests (S0), because the existing
equivalence spec shares the code under change.

## Technical Context

**Language/Version**: Scala 3.9 LTS, JDK 21

**Primary Dependencies**: none added

**Storage**: none touched

**Testing**: ScalaTest (`testVM`, Tier 1), the EEST Amsterdam corpus (`EestFixtureCorpusSpec`), the legacy
BlockchainTests (`LegacyPreByzantiumBlockchainTestsSpec`), Hive gates in CI, `scripts/bench/blockchain-test-bench.sh`

**Target Platform**: the node's JVM

**Project Type**: single project; `vm/` of the root module

**Performance Goals**: SC-001 (at least 30% less time on `loopMul`), SC-002 (no call-heavy regression above 5%)

**Constraints**: no consensus-visible change on either chain family; no tracer or RPC output change (FR-013)

**Scale/Scope**: S1 changes `ProgramState.scala`, `OpCode.scala` (call sites of two methods), `VM.scala` (watched
loop), three test specs, two new specs and three documents. S2 touches every gas computation in `vm/`.

## Constitution Check

*GATE: checked before Phase 0 and again after Phase 1.*

| Principle | How the plan complies |
|-----------|-----------------------|
| I. Consensus determinism | No rule changes. The consensus-change protocol was followed: `beacon` and `forge` analysed impact before this plan; each interpreter slice is reviewed by both before merge (FR-015). S0's digests come from the code before the change. |
| II. Spec-driven | Spec, plan and tasks precede code. Spec 021's documents are amended, not contradicted (FR-010). |
| III. Test discipline | S0 before any change; every slice passes FR-014's gates on its exact commit; tests are deterministic; the A/B benchmark uses medians and process CPU. |
| IV. Idiomatic Scala 3 | Two `var` members on a case class is a deliberate departure, confined by `private[vm]` mutators and a static check (FR-005), following spec 021's live stack. `formatCheck` before each PR. |
| V. Quality gates | CI green on the exact commit before merge; the new static check is a Tier 1 spec, so no workflow changes. |
| VI. Security | S2 bounds gas entering the interpreter (FR-012); no new input surface. |
| VII. Versioning and records | A changelog fragment per slice. No release target is set. |
| VIII. Shared backlog | B-1164 claimed; S2 and S3 get their own items when S1 merges. |

## Project Structure

### Documentation (this feature)

```text
specs/039-evm-frame-hot-path/
├── spec.md
├── plan.md
├── research.md
├── contracts/live-pc-gas.md
├── checklists/requirements.md
└── tasks.md
```

`data-model.md` and `quickstart.md` are not written: the one entity is `ProgramState`, described in the contract, and
the commands are in tasks.md, Gates.

### Source Code (repository root)

```text
src/main/scala/com/chipprbots/ethereum/vm/
├── ProgramState.scala      # S1: live pc and gas, advanceInPlace, jumpInPlace
├── OpCode.scala            # S1: the in-place call sites; S2: gas arithmetic
├── VM.scala                # S1: watched loop reads pc and gas before execute
└── EvmConfig.scala, FeeSchedule (in EvmConfig), PrecompiledContracts.scala   # S2, S3

src/test/scala/com/chipprbots/ethereum/vm/
├── StepDigestGoldenSpec.scala      # S0
├── InPlaceInstructionSpec.scala    # S1: FR-004, FR-006, FR-008, SC-004
├── StackOnlyTransitionSpec.scala, Push0Spec.scala, WordStackAllocationSpec.scala   # S1: copy before comparing
├── ExecPathEquivalenceSpec.scala   # unchanged

src/test/resources/vm/step-digests/   # S0: the recorded table
└── LivePcGasRatchetSpec.scala      # S1: FR-005, FR-007 (reads the compiled classes)
```

**Structure Decision**: everything stays in `vm/`; no new module, no new abstraction.

## Slices

One PR per slice, each into `staging`, each merged before the next starts.

| Slice | Content | Risk | Review |
|-------|---------|------|--------|
| S0 | Spec 039's documents; `StepDigestGoldenSpec` and its table, green on the unchanged interpreter; mutation evidence | none (tests and docs) | `forge` writes, `beacon` extends the ETH rows |
| S1 | Live `pc` and `gas` (FR-004 to FR-010) | consensus path, narrow | `beacon`, `forge` |
| — | Go/no-go for S2: spike 64-bit frame gas on top of S1 (FR-014). **Go**, 2026-12-25: research.md R-8 | | recorded on B-1164 |
| S2 | Signed 64-bit frame gas only; costs stay `BigInt`; one checked operand conversion; RPC clamp on the message (FR-011, FR-012). Prerequisite: B-1174 | consensus path, narrow in `src/main` (about ten lines of `ProgramState`, the comparison in `OpCode.execute`, `CallTxBuilder`), wider in tests (generators) | `beacon`, `forge`, `conduit`; `watchword` for the APPROVE row |
| — | Go/no-go for S3, on a profile and a spike taken after S2. **No-go** for 64-bit cost arithmetic (fee fields, cost sums with saturation, precompile gas); **go** for the narrow form below, to be dropped if the built form gains under 10% on `loopMul`: research.md R-10 | | recorded on B-1164 |
| S3 | Narrow: the constant cost of a `StackOnlyOp with ConstGas` as a `Long` from a lazy 256-entry table on `EvmConfig`; guard `cost >= 0 && cost <= gas` after `execute`'s four checks; everything else, and out of gas, on the `BigInt` path. New digest rows first | consensus path, narrow (`EvmConfig`, `OpCode.execute`, one new `ProgramState` mutator) | `beacon`, `forge` |

### S1 design

1. `ProgramState`: `gas` and `pc` become `var` constructor parameters. `copy` reads them at the time of the call, so
   it snapshots. `stepAndSpendGas` and `jumpAndSpendGas` are replaced by `private[vm] advanceInPlace(pcIncrement,
   gasSpent)` and `private[vm] jumpInPlace(dest, gasSpent)`, which assign and return `this`.
2. `OpCode.scala`: `StackOnlyOp.execAndSpendGas`, JUMP, JUMPI and `ImmediateStackOp` call the new names. Their error
   arms are unchanged (`withError(...).spendGas(gas)`, which copies). `StackOnlyOp.exec` (the zero-charge form, used
   by tests) keeps `step`, which copies.
3. `VM.exec`, watched loop: read `state.pc` and `state.gas` into locals before `execute`; the TRACE line and the
   `DebugTrace` line use the locals.
4. Scala cannot give a `var` parameter a narrower setter than getter, so the assignment rule is enforced from
   outside, on what the compiler produced: `LivePcGasRatchetSpec` (Tier 1) fails if a class other than `ProgramState`
   refers to `gas_=` or `pc_=`, if a `ProgramState` method other than the two mutators and the constructor writes
   either field, or if a tracer class has a field that holds a `ProgramState` (FR-007). No workflow change.
5. Tests: the three specs that reuse an input state copy it first. `InPlaceInstructionSpec` shows, for every fork's
   table: which instructions return the same object (exactly FR-004's list); that each of them has a zero state-gas
   delta; that a halting path returns a different object and leaves the input's `pc` and gas alone; that a copy taken
   before a step keeps its `pc` and gas; and that an unwatched loop of in-place instructions allocates no
   `ProgramState`.
6. Documents: spec 021 `data-model.md` §7 and `contracts/word-stack.md` §4–§5; `evm-hot-path.md`.

### Gates (every interpreter slice, on its exact commit)

```text
sbt compile-all
sbt "testOnly *StepDigestGoldenSpec* *ExecPathEquivalenceSpec* *InPlaceInstructionSpec* *EvmStackSizeSpec*"
sbt testVM
sbt "testOnly *TraceGoldenSpec* *TracerMemoryGoldenSpec* *TracerPreStepStackSpec*"
EEST_MIN_TESTS=26503 sbt "testOnly *EestFixtureCorpusSpec*"            # 26,503 of 26,503
FUKUII_LEGACY_TESTS_REQUIRED=1 sbt "testOnly *LegacyPreByzantiumBlockchainTestsSpec*"   # 6,817; 54,436 of 54,497, 61 pinned
sbt formatCheck
A/B benchmark: loopMul_d2g0v0_Cancun, Call50000_d0g1v0_Berlin (+ a storage-heavy fixture from S2)
CI: Tier 1 shards, Hive and EEST gates
```

## Complexity Tracking

| Violation | Why Needed | Simpler Alternative Rejected Because |
|-----------|------------|--------------------------------------|
| Mutable members on a case class | They are the copy being removed | A separate mutable frame object (D3) changes every instruction and four rebuild-from-pre-state sites |
| A check on compiled classes | The language cannot restrict the setter alone | Renaming the constructor parameters would change every `copy(gas = …)` site in `vm/` and the tests |
