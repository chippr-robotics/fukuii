# Feature Specification: EVM Interpreter Hot Path — Live Program Counter and Gas, Then 64-bit Gas

**Feature Branch**: one branch per slice (plan.md, Slices)

**Created**: 2026-12-25

**Status**: Done (2026-12-25). S0, the step-digest oracle (#2506); S1, live `pc` and gas (#2508); S2, the frame's gas as a signed 64-bit integer (#2511, after its prerequisite B-1174 in #2510); S3, narrowed to the constant cost of stack-only instructions from a per-config table (#2513). 64-bit cost arithmetic (the S3 first planned) was not built: research.md R-10.

**Input**: Backlog item B-1164: "EVM interpreter: one mutable frame instead of ProgramState.copy per instruction,
Long gas, per-basic-block gas and stack checks (needs a spec)", opened by the ethrex v35.0.0 comparison (B-1159) and
started on the maintainer's instruction, 2026-12-25: "start B-1164, route through beacon and forge".

**Closed** (2026-12-25):
- Reason: shipped. An instruction that only changes the stack advances `pc` and gas in place (`ProgramState.advanceInPlace`, `jumpInPlace`, `advanceInPlaceConst`; `StackOnlyOp` in `vm/OpCode.scala`); a frame's gas is a `Long` behind `ProgramState.frameGas`; constant costs come from `EvmConfig.constGas`. The contract is `contracts/live-pc-gas.md`, the working rules `.claude/agent-protocols/evm-hot-path.md`.
- Verification, per slice and on the exact commit: the recorded step and final-state digests (6,070 rows, fifteen chains, none changed by S1 to S3), `testVM`, the EEST Amsterdam corpus (26,503), the Hegotá devnet corpus (4,822), legacytests (6,817 and 54,436 of 54,497, 61 pinned), mutation evidence (research.md R-9, R-10), reviews by `forge` and `beacon` (and `watchword`, `conduit` on S2). `loopMul_d2g0v0_Cancun`, median per run on one 4-core machine, each slice against the one before (measured on different days, so the pairs do not chain exactly): S1 about 7 s to 4.5 s, S2 4.2 to 3.2 s, S3 3.3 to 2.6 s. The call-heavy fixture is unchanged (SC-002).
- Not done: SC-006, the real-block import comparison (reported, not a gate), was asked of the node-testing session and has not come back: B-1187. No-go, with evidence: 64-bit `FeeSchedule` fields, cost sums and precompile gas (R-10).
- Follow-ups outside this spec: B-1186 (call set-up is about 38% of a call-heavy transaction; D3's mutable frame is one answer, and needs its own spec), B-1175, B-1176, B-1179, B-1180, B-1181, B-1183. D4 (per-block gas and stack checks) has no item: no profile asks for it.

## Context

After B-1167 (#2503) an unwatched frame runs in a plain loop: fetch a byte, look the instruction up, call
`OpCode.execute`. What is left per instruction is the instruction itself and the price of keeping the frame's state
immutable.

- `ProgramState` is a case class of 28 fields. Every instruction builds at least one new one. Spec 021 made the
  stack and the memory live (shared by every copy and changed in place), so for an ADD, a PUSH or a DUP the copy
  exists only to carry a new `pc` and a new `gas`.
- Gas is `BigInt`: one subtraction, one comparison and, per instruction, a fee-schedule lookup that returns a
  `BigInt`.

Profile of hive's `loopMul_d2g0v0_Cancun` (544,046,022 gas) on staging after B-1167: `ProgramState` copy and
constructor about 36% of the time, `BigInt` gas and fee-schedule lookups about 12.5%, allocation about 3.5 GB/s of
which 99% is `ProgramState`.

### Measured before this spec (4 vCPU cloud container, JDK 21, hive's JVM flags)

Median seconds per round, six rounds per JVM (twelve for Call50000), alternating A and B in one session. A is staging
at `6f3b4d13`. B is a four-line spike of slice S1 (not committed): `pc` and `gas` assignable, and the two fused
transitions (`stepAndSpendGas`, `jumpAndSpendGas`) assigning them instead of copying.

| Fixture | A, median s | B, median s | A, process CPU s | B, process CPU s |
|---------|-------------|-------------|------------------|------------------|
| `loopMul_d2g0v0_Cancun` (arithmetic loop) | 8.24, 8.42, 7.85 | 5.02, 4.60, 4.09 | 56.7, 58.5, 54.5 | 37.5, 35.8, 31.1 |
| `Call50000_d0g1v0_Berlin` (50,000 calls) | 0.385, 0.370, 0.365 | 0.355, 0.370, 0.360 | 15.4, 14.6, 15.3 | 14.8, 15.1, 14.6 |

Both fixtures' post-state checks passed on B. Under `testVM` the change fails seven tests in three specs (`StackOnlyTransitionSpec` 4, `Push0Spec` 2,
`AmsterdamOpCodesSpec` 1), all of which reuse the input state after executing on it. (The spike's own run was cut
short and showed six; the seventh came from the full run on S1.) The numbers
say what the first slice is worth on an arithmetic loop (roughly 65 Mgas/s to 110–130 Mgas/s on this box) and that
it does nothing for a call-heavy block. They are from one machine; real-block import is measured by the
`dev-node-testing` session, not here.

### What the reviews decided

`beacon` (ETH) and `forge` (ETC) each read the interpreter for this spec before it was written (2026-12-25). Both
recommend the same order, and their constraints are the requirements below.

| Design | Verdict |
|--------|---------|
| D1: live `pc` and `gas` for instructions that only change the stack | In scope, first (S1) |
| D2: frame gas and gas costs in signed 64-bit | In scope, after D1 (S2, S3), only if measured worth it (FR-014) |
| D3: one mutable frame object for all per-frame state | Out of scope. Four sites rebuild from the pre-instruction state (EIP-8037 shortfall, CREATE's `InvalidCall`, a failed CALL, `calcStartGas`); a later spec, only if a profile taken after S3 justifies it |
| D4: gas and stack checks batched per basic block, cached by code hash | Out of scope, own spec. Batching changes which error is reported, what a trace shows and, on Amsterdam, which reads a block access list records at an out-of-gas |

Both also said `ExecPathEquivalenceSpec` is not an oracle for this work: its two loops call the same
`OpCode.execute`, so a defect in `execute` is the same in both. Hence slice S0.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A block of arithmetic-heavy code imports faster, with identical results (Priority: P1)

A node operator importing blocks (ETC, Mordor, Ethereum mainnet, Sepolia) gets more gas per second through the
interpreter on computation-heavy transactions, and every block, receipt and state root is what it was.

**Why this priority**: It is the measured half of the gain, it is the smallest change, and nothing later depends on
anything else.

**Independent Test**: Run the A/B benchmark on `loopMul` and `Call50000` and the conformance gates of FR-013 on the
slice's commit; compare with the commit before it.

**Acceptance Scenarios**:

1. **Given** an unwatched frame executing instructions that only change the stack, **When** each one completes
   without halting, **Then** no `ProgramState` is allocated for it and its `pc`, `gas` and stack are what the
   copying implementation produced.
2. **Given** any program of the step-digest corpus on any of its chains, **When** it runs traced and untraced on the
   new code, **Then** its per-step digest and its final-state digest equal the ones recorded from the code before
   this spec.
3. **Given** a frame with a tracer, TRACE logging or `DebugTrace` on, **When** an instruction that updates in place
   runs, **Then** every hook and log line reports the pre-instruction `pc` and `gas` it reported before.
4. **Given** the EEST Amsterdam corpus and the legacy BlockchainTests, **When** they run on the new code, **Then**
   the pass counts are unchanged: 26,503 of 26,503, and 6,817 plus 54,436 of 54,497 with the same 61 pinned failures.

---

### User Story 2 - A reviewer can tell an old-interpreter result from a new one (Priority: P1)

A reviewer of any slice has a check that does not share code with the change: per-step and final-state digests
recorded from the interpreter as it was before this spec, for every era of both chain families.

**Why this priority**: It lands before any interpreter change (S0) and gates every later slice.

**Independent Test**: The digest spec passes on staging before S1. A deliberate off-by-one in a gas charge, a `pc`
advance or an error path makes it fail.

**Acceptance Scenarios**:

1. **Given** the recorded digests, **When** the spec runs on the unchanged interpreter, **Then** every row matches.
2. **Given** a mutation of one instruction's gas, `pc` step or halting behaviour, **When** the spec runs, **Then** at
   least one row fails and names the chain and program.
3. **Given** a row that exercises a cost beyond 2^63 (memory offset, copy length, CALL gas request, MODEXP),
   **When** it runs, **Then** its digest pins today's outcome, so slice S2 is checked against it.

---

### User Story 3 - Gas arithmetic stops allocating (Priority: P2)

The same operator gets a further gain on every instruction, including calls and storage, because gas is a machine
word instead of an arbitrary-precision integer.

**Why this priority**: It touches every instruction's gas path and the call rules of every era, for a smaller
measured share (about 12.5% of the profile before S1). It is worth its risk only if a measurement taken after S1
says so (FR-014).

**Independent Test**: The digest spec including the overflow rows, the conformance gates, and the A/B benchmark on
three fixtures.

**Acceptance Scenarios**:

1. **Given** frame gas of at most 2^63−1, **When** any instruction's cost exceeds that, **Then** the outcome is the
   one recorded before S2: out of gas with the frame's gas consumed, or, for a CALL-family gas request from EIP-150
   on, the 63/64 cap. **And given** a frame holding more than 2^62 gas that calls, **Then** its gas after the call
   is the recorded value although the running value passed 2^63−1 between the credit and the charge.
2. **Given** an `eth_call` or `eth_estimateGas` whose gas argument exceeds 2^63−1 with the gas cap disabled,
   **When** it runs, **Then** it runs with 2^63−1 (FR-012) and the change is in the changelog.
3. **Given** CREATE's deposit shortfall on Amsterdam, **When** it leaves the frame with negative gas, **Then** the
   pinned fixture (`create-preflight-oog.eth-amsterdam.json`, `"used": -12000`) is unchanged. *(Amended by B-1179,
   after this spec closed: the shortfall now ends the frame at 0, and the fixture reads `"used": 0`. Signed frame gas
   stays; this scenario was the behaviour S2 had to preserve, not a rule.)*

### Edge Cases

- GAS, PC and PUSHn read `gas` and `pc` from before their own instruction; an in-place update must come after the
  stack effect.
- An instruction that halts (stack underflow or overflow, out of gas, invalid jump, invalid immediate, static
  context) must leave the frame's `pc` and `gas` for the error path to copy from.
- A watched frame hands the same state object to `onStep` as "after" and then executes on it again: a tracer that
  kept the reference would read later values.
- A frame switches from watched to unwatched mid-frame (TRACE turned off; B-1167).
- A parent frame's state is held across a child call; the child has its own state, so the parent's `pc` and `gas`
  do not move while the child runs.
- Pre-EIP-150 calls forward all requested gas (out of gas if more than is left); from EIP-150 the request is capped
  at 63/64 and is never an out-of-gas by itself. The request is a 256-bit stack word.
- A failed call credits the child's start gas back before the outer charge is applied, so an intermediate sum can
  pass 2^63−1 while both the start and the end fit.
- The memory-expansion sentinel is 2^255−1, MODEXP's price can reach about 2^92, and copy, SHA3 and LOG multiply
  sizes that are 256-bit stack words.
- A transaction's `gasLimit` field is 256-bit on the wire; the block's gas limit (at most 2^63−1) is what bounds it
  on import and in the miner.
- Pre-Byzantium receipts carry intermediate state roots, so `gasUsed` of every transaction matters exactly.
- ETC eras price the same bytecode differently; nothing may be cached by code alone.

## Requirements *(mandatory)*

### Functional Requirements

**Oracle (S0)**

- **FR-001**: A checked-in table of digests MUST be recorded from the interpreter at the commit before S1, for a
  corpus of programs on every era of the ETC ladder (Frontier to Spiral, Wasp, Stinger) and on Cancun, Osaka,
  Amsterdam and Bogotá. Each row carries a per-step digest of a traced run (`pc`, instruction, gas before, gas after, call
  depth, stack depth, error) and a final-state digest of an untraced run (gas, `pc`, error, return data, refund,
  logs, deletions, warm sets, world changes, the EIP-8037 counters and, on Amsterdam, the recorded block accesses).
- **FR-002**: The corpus MUST include rows whose costs or gas requests exceed 2^63−1 (memory offset and length,
  copy length, SHA3, LOG, EXP, CALL-family gas requests before and after EIP-150, CREATE, MODEXP), and rows for
  every halting path of an instruction that updates in place.
- **FR-003**: The table MUST be regenerated only by an explicit switch, and a slice that changes a row MUST say why
  in its PR. No slice of this spec is expected to change one.

**Live `pc` and `gas` (S1)**

- **FR-004**: `pc` and `gas` MUST be updated in place only by instructions that change nothing but the stack, `pc`
  and gas, and only on a path that does not halt: `StackOnlyOp`, a taken JUMP, either non-error arm of JUMPI, and a
  successful DUPN, SWAPN or EXCHANGE. Every other instruction and every error path MUST keep copying.
  *Amended by B-1268:* also by an `InPlaceStepOp`, on the state its effect returned, under contracts/live-pc-gas.md §5b.
  The set is listed by name in `LivePcGasRatchetSpec`. Every error path still copies.
- **FR-005**: In-place updates MUST go through new, separately named mutators visible only inside the `vm` package.
  `step`, `goto`, `spendGas` and `copy` MUST keep their copying behaviour. A static check in CI MUST fail on an
  assignment to `pc` or `gas` anywhere else.
- **FR-006**: In an instruction that updates in place, the update MUST be the last thing it does, after its stack
  effect and every check.
- **FR-007**: A copy of a state MUST snapshot `pc` and `gas`. A tracer's `prevState` MUST be a copy taken before the
  instruction; no tracer and no caller may keep a reference to a live state and read `pc` or `gas` from it later.
  The watched loop MUST read the pre-instruction `pc` and `gas` before executing, for its own log lines.
- **FR-008**: An instruction that updates in place MUST have no state-gas charge (EIP-8037) in any fork, and a test
  MUST fail if one acquires it.
  *Amended by B-1268:* SSTORE, an `InPlaceStepOp`, is the one exception; its effect MUST return a copy.
- **FR-009**: Frames MUST NOT be pooled or reused across calls.
- **FR-010**: Spec 021's `data-model.md` §7 and `contracts/word-stack.md` §4–§5, and
  `.claude/agent-protocols/evm-hot-path.md`, MUST be amended to state the live-`pc`-and-gas rule beside the
  live-stack rule.

**64-bit gas (S2, S3)**

- **FR-011**: Frame gas MUST be a signed 64-bit integer (S2). In S2 every cost, fee value, `startGas`,
  `gasRemaining`, the EIP-8037 counters and refunds stay arbitrary-precision, and no cost sum is computed in 64-bit
  (amended 2026-12-25 after the spike and both impact analyses, research.md R-8; the first text required saturating
  cost arithmetic, which is S3's and only if S3 is built). The rules, in `contracts/live-pc-gas.md` §7:
  - affordability is decided in exact arithmetic before a charge is applied;
  - an arbitrary-precision operand reaches frame gas through one checked conversion that throws when the value does
    not fit in 64 bits, never through a bare truncation;
  - additions to and subtractions from frame gas are plain 64-bit operations. A CALL-family instruction credits the
    child's leftover before it charges its own cost, so the running value may wrap in between; the result is exact.
    Nothing may compare, widen or render frame gas in that window, and neither the result nor its sign is checked;
  - a frame may start below zero when a gas estimate tries a limit under the intrinsic cost. (Until B-1179 frame gas
    was also negative after CREATE or CREATE2's account-charge shortfall on Amsterdam and after APPROVE's halt when
    the instruction also expanded memory; both halts now end the frame at 0.)
  A CALL-family gas request keeps today's arithmetic (the 63/64 cap from EIP-150; out of gas before it). Refunds
  stay signed. Intrinsic gas and the calldata floors (EIP-7623, EIP-7976) stay as they are.

  S3, as narrowed on 2026-12-25 (research.md R-10): the cost of an instruction that is both stack-only and
  constant-gas MAY be read as a 64-bit value from a table held by the fork's configuration, built from that
  configuration's own opcode table and fee schedule. The values are the ones the arbitrary-precision path gives; an
  instruction is in the table only if its cost is a function of the fee schedule alone; an entry that is absent, and
  every out-of-gas outcome, takes the arbitrary-precision path unchanged. No cost sum, no `FeeSchedule` field and no
  precompile price becomes 64-bit in this spec (`contracts/live-pc-gas.md` §8).
- **FR-012**: Gas entering the interpreter MUST be at most 2^63−1. Block import through the header validator and
  block building are bounded by the header's gas limit; `engine_newPayload`'s inline header checks have no such
  maximum today and MUST get one before S2 (B-1174, its own consensus commit). For RPC calls with the gas cap
  disabled, a larger explicit request MUST be clamped to 2^63−1, on the message's gas limit (where used gas is
  computed as limit minus remainder), not at the frame. go-ethereum and core-geth give 2^63−1 for an absent gas
  argument with the cap disabled, as fukuii does, and pass an explicit larger value through (both read from their
  `master` branches by the reviewers, not from a pinned release), so the clamp is a divergence for that one input.
  It is the one outwardly visible change of the spec and needs a changelog entry; `conduit` reviews it.
- **FR-013**: Fee values, opcode tables, refund settlement, `saveNewContract`, error precedence, error text, the
  order of EIP-7928 recording and every tracer and RPC output MUST NOT change in any slice. Precompile pricing and
  `FeeSchedule` field types do not change in this spec (S3 was narrowed; FR-011).

**Gates and go/no-go**

- **FR-014**: Every slice MUST pass, on its exact commit: the step-digest spec; `testVM`; the trace goldens
  (`TraceGoldenSpec`, `TracerMemoryGoldenSpec`, `TracerPreStepStackSpec`); `ExecPathEquivalenceSpec`;
  `EvmStackSizeSpec`; the EEST Amsterdam corpus (26,503); the legacy BlockchainTests (6,817 and 54,497 with the 61
  pinned failures); CI's Tier 1 and Hive gates; and an A/B benchmark, medians of at least six rounds per JVM and
  process CPU, on an arithmetic, a call-heavy and (from S2) a storage-heavy fixture. S2 starts only if a spike of it
  on top of S1 improves the median of at least one fixture by 10% or more; otherwise S2 and S3 are parked and the
  spec closes at S1.
- **FR-015**: Every interpreter slice MUST be reviewed by `beacon` and `forge` before merge. `beacon` signs the
  EIP-8037 shortfall and rollback paths; `forge` signs the pre-EIP-150 call rules and pre-Byzantium receipts.

### Key Entities

- **Frame state** (`ProgramState`): the per-frame record. After S1 three of its members are live (stack, memory,
  and now `pc` and `gas`); the rest are replaced by copy.
- **Step digest**: a hash over one traced run's steps, and a hash of one untraced run's final state, keyed by chain
  and program.
- **In-place instruction**: an instruction that may update `pc` and `gas` without a copy (FR-004).

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: After S1, the median round of `loopMul_d2g0v0_Cancun` takes at least 30% less time than on the commit
  before it, in an alternating A/B run of six rounds per JVM (the spike measured 39% to 48%).
- **SC-002**: After each slice, the median round of the call-heavy fixture is no more than 5% slower than before it.
- **SC-003**: Every recorded digest, every trace golden and every conformance count of FR-014 is unchanged after
  each slice.
- **SC-004**: After S1, an unwatched frame allocates no `ProgramState` for an in-place instruction, shown by an
  allocation test in the style of `WordStackAllocationSpec`.
- **SC-005**: After S2, an in-place instruction with a constant cost allocates nothing for gas, shown by the
  allocation test of SC-004 measuring zero bytes. (GAS still builds the word it pushes.)
- **SC-006**: A real-block import comparison (before and after S1) is recorded on B-1164 by the node-testing
  session; it is reported, not a gate.

## Assumptions

- The header gas limit stays bounded at 2^63−1 on every supported chain (`BlockHeaderValidatorSkeleton`).
- Hive's JVM flags, which force-inline `ProgramState`'s constructor, stay as they are; they matter less after S1.
- The benchmark harness's `cpu_seconds` field is not used (B-1172); process CPU is taken from the child process.
- Clamping an over-large RPC gas argument (FR-012) is acceptable to the maintainer. It is the default chosen here
  because rejecting would turn a working call into an error; it is settled again when S2 is planned.
- D3 and D4 get their own specs if they are ever wanted; this spec does not prepare for them beyond keeping the
  in-place rules narrow.
