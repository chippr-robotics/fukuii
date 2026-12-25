# Research: EVM Interpreter Hot Path

Findings the spec and plan rest on. Measurements are from one 4 vCPU cloud container (JDK 21, hive's JVM flags) and
say nothing about another machine.

## R-1 Where the time goes after B-1167

JFR of `loopMul_d2g0v0_Cancun` on staging after B-1167's guard change: `ProgramState` copy and constructor about 36%,
`BigInt` gas and fee-schedule lookups about 12.5%, the loop itself 18%, `OpCode.execute` 6%, stack and word arithmetic
6%, code byte fetch about 8%. Allocation about 3.5 GB/s, 99% of it `ProgramState` through `copy`.

## R-2 Spike of S1

Four lines in `ProgramState.scala`: `pc` and `gas` declared `var`, and `stepAndSpendGas` / `jumpAndSpendGas` assigning
instead of copying. Not committed. Results are the table in spec.md, Context. Under `testVM` it failed six tests in
two specs, `StackOnlyTransitionSpec` (4) and `Push0Spec` (2); each reuses its input state after executing on it.
That run was cut short. The full run on S1 found a seventh, in `AmsterdamOpCodesSpec`, of the same kind, and both
reviewers pointed out that `testVM` runs tagged tests only, so the untagged opcode specs were run by name.

**Decision**: S1 is worth doing on its own. **Rejected**: starting with 64-bit gas (smaller share, wider change).

## R-3 Why the two fused transitions are the whole of S1

`StackOnlyOp.execAndSpendGas` is `stackEffect(state)` then `state.stepAndSpendGas(pcIncrement, gas)`. JUMP, JUMPI and
`ImmediateStackOp` (DUPN, SWAPN, EXCHANGE) call `stepAndSpendGas` or `jumpAndSpendGas` on their non-error arms and
`withError(...).spendGas(gas)` on their error arms. So every in-place site already goes through two methods, and every
error arm already copies. S1 renames the two methods (FR-005) and changes their bodies.

`OpCode.execute` reads `state` again after `execAndSpendGas` only on the state-gas arms, and the state-gas delta of
every in-place instruction is zero (FR-008). Its out-of-gas arm copies before anything ran.

## R-4 Who reads a state after executing on it

| Site | Reads | Consequence |
|------|-------|-------------|
| `VM.exec` watched loop, untraced (`log.trace`, `DebugTrace` line) | `state.pc`, `state.gas` after `execute` | Read both before `execute` (FR-007) |
| `VM.exec` watched loop, traced | `before` is `state.withStack(snapshot)`, a copy | Safe |
| Tracers (`StructLogTracer`, `CallTracer`, `PrestateTracer`, `AccessListTracer`, `VmTracer`, `ValidationPrefixTracer`) | values of `prevState` / `nextState` inside the hook | Safe as written; none stores a state. `LivePcGasRatchetSpec` forbids a tracer field that holds one |
| `CallOp`, `CreateOp` | the parent's state across the child | Safe: the child has its own state and the parent does not execute meanwhile |
| EIP-8037 shortfall and rollback (`OpCode.execute`, `ProgramState`) | pre-instruction world, refund, logs | Not in-place instructions; safe under D1, blocks D3 |
| Tests | `StackOnlyTransitionSpec`, `Push0Spec`; `WordStackAllocationSpec` re-executes one state | Rewritten to copy first, or to read `pc` and gas first |

`FrameTxExecutor` and `BlockPreparator` see only a `ProgramResult`.

## R-5 The oracle

`ExecPathEquivalenceSpec` compares the watched and the unwatched loop. Both call the same `OpCode.execute`, so it
cannot see a defect in an instruction. The independent check is a recording of the old interpreter's behaviour.

**Decision**: digests recorded from the commit before S1, checked in, regenerated only by a switch (FR-001 to
FR-003). As recorded: 677 programs, 5,959 rows (ETC 3,643 over eleven eras; Cancun 474, Osaka 519, Amsterdam 646,
Bogotá 677, added for the frame-transaction rows). Not expressed: the pre-execution charges of EIP-2780 and EIP-7702
(the rig starts at the top frame), the call-depth limit, nonce overflow. The ETH headers take fork timestamps from
the shipped configs, so rescheduling a fork moves the TIMESTAMP rows. Five deliberate defects each failed named rows:
ADD charged `G_low` (84), PUSH `pc` short by one (4,024), JUMPI not-taken jumping (70), out-of-gas keeping its gas
(1,835), a CALL request truncated to 64 bits (440); `ExecPathEquivalenceSpec` passed on three of the five. **Rejected**: a second interpreter in test code (2,300 lines to keep in step); a two-JVM differential as the
only check (`scripts/spec020/differential.sh` has host paths and cannot run in CI). The two-JVM A/B over fixture
files stays as a manual gate, because fixture post-state checks are an end-state oracle over 80,000 cases.

## R-6 64-bit gas: bounds

- Header gas limit is at most 2^63−1 (`BlockHeaderValidatorSkeleton.scala:240`). A transaction's `gasLimit` is
  256-bit on the wire and bounded by block capacity on import and in the miner. Osaka caps a transaction at 2^24;
  Amsterdam caps execution gas only, so the state-gas reservoir can be larger than that cap.
- RPC: `gas` is a uint64, capped at 50,000,000 by default; with `gas-cap = 0`, up to 2^64−1 passes
  (`CallTxBuilder.scala:100`). `eth_simulateV1` clamps to 50,000,000.
- Costs that exceed 2^63−1: the memory sentinel 2^255−1 (`EvmConfig.scala:550`), a CALL's raw gas request, MODEXP
  (about 2^92), and products of 256-bit sizes in copy, SHA3 and LOG. Real memory cost is at most about 2^43.
- Gas must be signed: CREATE's deposit shortfall leaves negative gas (`create-preflight-oog.eth-amsterdam.json`).
- A failed call credits the child's start gas (`OpCode.scala:1812`, `1861`) before the outer charge (`1715`).
- A wrapped cost sum would pass `state.gas >= preStateCost` (`OpCode.scala:1672`) and record a false block-access
  read; hence saturation.

What S0's overflow rows pinned (forge, 2026-12-25):

- `opcodeGasCost` on an out-of-gas state holds the raw cost, up to about 260 bits. Nothing prints it:
  `StructLogTracer.onStep` writes `gasCost` 0 for every exceptional halt, so its out-of-gas branch in `gasCost` is
  never reached (beacon, read at `StructLogTracer.scala:153`, `178`). S2 may saturate the field, and the digest
  renders it capped at 2^63−1 so that those rows do not move when it does.
- A CALL-family request above what is left is capped at 63/64 from EIP-150 and is out of gas before it.
- A zero-length region at offset 2^256−1 is free, except RETURNDATACOPY from that offset (`ReturnDataOverflow`).
- MODEXP with only a huge base length is payable at 2^63−1 frame gas: it succeeds from Atlantis to Cancun and fails
  from Osaka.
- A halted frame can hold non-zero gas until `toResult`: InvalidJump, the stack errors and InitCodeSizeLimit do.
  On Amsterdam, a CREATE or CREATE2 whose account charge cannot be met leaves −12,002 and −12,008.

**Decision**: saturating cost arithmetic; a saturated cost is out of gas; RPC gas clamped (FR-011, FR-012).
Equivalence argument: with frame gas at most 2^63−1, any cost above it already fails `cost > gas` today.
**Open for S2's plan**: whether fee constants move with frame gas or after it (S2 against S3), and the exact
go-ethereum behaviour at each overflow point, which neither reviewer could check without its source.

## R-8 Go/no-go for 64-bit gas (2026-12-25, on S1)

**Profile.** Java Flight Recorder on `loopMul_d2g0v0_Cancun`, S1 classes, 8 rounds, 2,334 samples inside the
interpreter: `ProgramState.gas_$eq` 16.8% self time (a reference store, so it carries the collector's write barrier),
`advanceInPlace` 22.8% inclusive, `BigInt.-` 7.9%, `BigInt.apply` 4.4%, `longEncoding` and `signum` 4.7% each.
99.2% of sampled allocation is `scala.math.BigInt`.

**Spike.** Ten changed lines, not committed: `ProgramState.gas` as `Long`, nine `.toLong` conversions in
`ProgramState.scala`, and `!cost.isValidLong || cost.toLong > state.gas` in `OpCode.execute`. Everything else in
`src/main` compiled unchanged, because a read of `state.gas` widens to `BigInt` where one is expected. Same machine and
method as R-2, S1 (B) against the spike (C), B C B C B C, median seconds per round:

| Fixture | S1 | Spike |
|---|---|---|
| `loopMul_d2g0v0_Cancun` (6 rounds) | 3.79, 3.81, 4.60 | 3.01, 3.02, 2.94 |
| `Call50000_d0g1v0_Berlin` (12 rounds) | 0.390, 0.400, 0.355 | 0.355, 0.340, 0.370 |

Both fixtures passed. The spike is a measurement, not a design: `.toLong` truncates. No storage-heavy fixture runs in
the harness yet.

**Decision.** Go, and narrower than planned: only the frame's gas changes type in S2. Costs stay `BigInt`, so S2 has
no saturating arithmetic; that belongs to S3, which gets its own measurement.

**What the impact analyses changed** (`forge` for ETC, `beacon` for ETH, both by reading; neither ran the build):

- *A credit comes before its debit.* A CALL-family `exec` credits the child's leftover (`OpCode.scala`, the two
  `spendGas` calls with a negative amount) and the instruction's whole cost is charged afterwards by
  `CallOp.execute` (`exec(state).spendGas(gas)`). With more than about 2^62 gas the running value passes 2^63−1 in between. Plain 64-bit arithmetic
  wraps and unwraps to the exact result; a checked addition throws on valid blocks. The legacy corpus has 308 valid
  transactions with a gas limit above 2^62 (18 at exactly 2^63−1), and the digest rows at top gas cover it. So the
  conversion checks an operand's range and nothing checks a result.
- *Negative frame gas has three sources:* the Amsterdam CREATE and CREATE2 account-charge shortfall (pinned);
  APPROVE's halt, which zeroes gas and is then charged the memory expansion (Bogotá today; ETC once Stinger adopts
  it); and a gas estimate that starts a frame below the intrinsic cost.
- *The clamp goes on the message.* `StxLedger` and `BlockPreparator` compute used gas as the limit minus the
  remainder; clamping at the frame would report the clamped-off gas as used.
- *`engine_newPayload` has no 2^63−1 maximum* on the gas limit (its inline checks do not go through the skeleton
  validator). Already present; B-1174; fixed before S2 so that the conversion cannot throw where the answer is INVALID.
- *Reference clients:* with the cap disabled, an absent gas argument is 2^63−1 in go-ethereum and core-geth, as here;
  an explicit larger value is passed through. Read from both `master` branches, no pinned release.
- *Tests.* `Long` against `BigInt` under ScalaTest compares by value in both directions (checked against the
  project's jars), so existing assertions keep their meaning. About fifteen sites stop compiling. The risk is the
  generators: `Generators.scala` defaults a frame's gas to 2^256−1, which a truncation would turn into −1 and which
  `OpCodeTesting.verifyGas` would then accept; they move to 2^63−1 in the same PR.
- *Two reads become 64-bit subtractions* (`VmTracer`'s step cost and the TRACE log line); neither is consensus and
  neither can overflow on a reachable state; the tracer's is widened anyway. A future `state.gas * 63 / 64` would
  compile and overflow, so a source check forbids `Long` multiplication and division on frame gas in `vm/`.

## R-9 S2 as built (2026-12-25)

**Measured**, S1 classes against S2 classes, alternating, three runs each, medians of the rounds, 4 vCPU:

| Fixture | S1 | S2 |
|---|---|---|
| `loopMul_d2g0v0_Cancun` (6 rounds) | 4.23, 4.40, 4.22 s | 3.25, 3.18, 3.26 s |
| `Call50000_d0g1v0_Berlin` (12 rounds) | 0.35, 0.35, 0.36 s | 0.35, 0.34, 0.34 s |
| `sstore_combinations_initial21_2`, 453 Berlin cases (60 rounds, four runs) | 0.080, 0.090, 0.075, 0.090 s | 0.080, 0.080, 0.080, 0.080 s |

Four in-place steps allocate 0 bytes (`WordStackAllocationSpec`; 120 after S1, 576 before it). The storage fixture
is 453 small blocks in under a tenth of a second, so it shows no regression rather than a gain: it is mostly block
import around short transactions. A storage-heavy single transaction that the harness runs is still missing.

**Mutations.** Each mistake the impact analyses named was made, the suites run, and the change reverted:

| Mistake | Caught by |
|---|---|
| `Math.subtractExact` in `spendGas` | 422 digest rows; `FrameGasSpec`'s credit-then-charge test; F04 on Frontier and Homestead |
| bare `gas.toLong > state.gas` in `execute` | `StepDigestGoldenSpec` aborts (a memory instruction with the sentinel cost runs and `Memory.grow` refuses 2^31 bytes); `FrameGasSpec` (cost outside 64 bits; the source check); F05; `OpCodeContractSpec` W04 |
| pre-EIP-150 request truncated to 64 bits | 40 digest rows; F04 on Frontier and Homestead |
| 63/64 computed in `Long` | 933 digest rows |

**Reviews of the diff** (`beacon`, `forge`, `watchword`; by reading, none ran the build): no consensus defect. They
corrected one statement that S2's own documents made: a call's net gas is NOT bounded by the gas before the
instruction on Amsterdam, where a merged child refill returns state gas the caller paid earlier; the bound that
holds is `gas + stateGasFromGasLeft` at most its value at frame entry. `watchword` confirmed that the frame pool
applies the 2^24 execution-gas bound before a peer's transaction is simulated, so `frameGas` cannot be made to throw
from the network. Follow-ups: B-1179 (end APPROVE's halt and the CREATE shortfall at 0), B-1180 (more Bogotá rows).

## R-10 Go/no-go for S3 (2026-12-25, on merged S2)

**Profile.** Java Flight Recorder, merged S2 (`34105a09`), self time on the EVM thread.

| `loopMul_d2g0v0_Cancun`, 2,150 samples | | `Call50000_d0g1v0_Berlin`, 597 samples | |
|---|---|---|---|
| `VM.exec` | 43.9% | `VM.exec` | 14.7% |
| stack (`pushImmediate`, `exchangeSlots`, `dup`, `ensure`) | 15% | `Address.apply` | 11.7% |
| division kernels | 14% | `ProgramState.copy` | 11.6% |
| `OpCode.execute` | 12.6% | access-set `concat` | 7.7% |
| `BigInt.isValidLong` | 6.7% | `CallOp.peekParams` | 7.0% |
| `OpCode.baseGas` | 3.2% | `BigInt.isValidLong`, `compare`, `apply` | 6.2%, 3.0%, 1.8% |

The arithmetic fixture allocates nothing on the EVM path any more. On the call-heavy one, cost arithmetic is at most
11% and call set-up about 38%.

**Spike.** 64 lines, not committed: an instruction that is `StackOnlyOp with ConstGas` takes
`if cost <= gas then { stackEffect; pc += n; gas -= cost }` after `execute`'s checks, with `cost` a `Long` cached
per fee schedule. `loopMul`, merged S2 against the spike, four runs of 6 rounds each: best round 3.21 to 3.68 s
against 2.53 to 2.87 s, medians 3.43 to 4.17 s against 2.60 to 3.29 s. The machine was noisy (two identical builds
differed by up to 0.3 s), so this is "about a fifth", not a figure. `Call50000` unchanged; fixture checks passed.
The gain is larger than the profile's 10% for the cost read because the path also loses a megamorphic call
(`baseGasFn`) and the second conversion in `advanceInPlace`.

**Decision.** No-go for S3 as first written (fee fields, every cost sum with saturation, precompile gas): where
cost arithmetic is not constant it is a small share, and it is where a truncation would change consensus. Go for
the narrow form, to be dropped if the built form gains under 10% on `loopMul` (`forge`). What the profile says
about call-heavy code (call set-up) is outside this spec.

**What the impact analyses changed** (`forge`, `beacon`; by reading, neither ran the build):

- The proposed "absent" value −1 passes `cost <= gas` for any gas of −1 or more: an absent instruction would run and
  be credited one gas. The guard is `cost >= 0 && cost <= gas`. 2^63−1 is no better a marker: a frame can hold it.
- The table is a plain `lazy val` of `EvmConfig`, filled completely before it is visible and never written again.
  The spike's per-opcode cache is a data race whose failure is a zero cost; a config is built several times per
  transaction with a new fee schedule each time, so an identity cache would also thrash.
- Filled from `opCodeFor(byte)`, the resolved mapping, not the opcode list (last wins on a clash). A cost that is
  negative or does not fit 64 bits is absent, not an error, and keeps today's outcome (`beacon`; `forge` had asked
  for the throwing conversion, and accepted this at review).
- The five tiers read by eligible instructions (`G_base`, `G_verylow`, `G_low`, `G_mid`, `G_jumpdest`) are set in
  the Frontier schedule and never overridden, on either chain family. So no digest row and no block corpus can see
  a table built from the wrong schedule: only a synthetic schedule can, and the tests need one.
- Eligible: 108 instructions on Spiral, Wasp and Cancun; 109 on Osaka (CLZ); 110 on Amsterdam and Bogotá (SLOTNUM).
  None overrides `baseGas`, `calcGas` or `varGas`. EXP is stack-only but not constant-gas; BALANCE, EXTCODE*, SLOAD
  are constant-gas with a warm/cold `baseGas` but not stack-only; the frame-transaction instructions are neither.
- `calcGas` has no side effect for these instructions; EIP-7928 recording on the success path is in `exec` of
  state-reading instructions, none eligible; `stateGasDelta` is overridden only by SSTORE and SELFDESTRUCT.
- JUMP and JUMPI stay on the arbitrary-precision path: they have an error arm that charges.
- No digest row ran an eligible instruction in EIP-8141's pure context: rows first.

**The built form** (2026-12-25, merged S2 `34105a09` against the S3 commit, alternating, same machine):

| Fixture | S2, median per run | S3, median per run |
|---|---|---|
| `loopMul_d2g0v0_Cancun`, 4 runs of 6 rounds | 3.43, 3.17, 3.25, 3.16 s | 2.65, 2.66, 2.58, 2.56 s |
| `Call50000_d0g1v0_Berlin`, 3 runs of 12 rounds | 0.385, 0.445, 0.450 s | 0.415, 0.395, 0.355 s |
| `sstore_combinations_initial21_2` (453 blocks), 3 runs of 60 rounds | 0.100, 0.085, 0.080 s | 0.095, 0.080, 0.080 s |

`loopMul`: 18 to 23% by run, 19% on the mean of medians, so above the 10% floor. The other two are inside the
run-to-run spread (process CPU: 17.2 against 16.6 s, and 123.8 against 122.9 s on average): not slower.

**Mutations of the built form**, each applied alone and run against `ConstCostTableSpec`, the step digests,
`ExecPathEquivalenceSpec`, `InPlaceInstructionSpec`, the three ratchets, `EtcOpCodeEdgeRowsSpec` and
`OpCodeContractSpec` (132 tests, 6,070 rows):

| Mutation | Tests failing | Digest rows | What sees it |
|---|---|---|---|
| table from a fixed (Frontier) schedule | 2 | 0 | the synthetic schedule only |
| table shared by configs with the same opcode list (survives `copy`) | 2 | 0 | the synthetic schedule after `copy` only |
| `cost >= 0` dropped from the guard | 2 | 0 | CLZ, PUSH0, SHL under a config without them; a cost of 2^63 or more |
| `<` for `<=` | 0 | 0 | equivalent: at gas = cost the `BigInt` path makes the same step |
| no affordability check | 22 | 328 | |
| eligible = `StackOnlyOp` (EXP joins) | 41 | 60 | |
| eligible = `ConstGas` (BALANCE, SLOAD join) | 87 | 2,887 | the base class's transition throws |
| fast path before the underflow check | 22 | 145 | |
| fast path before the overflow check | 18 | 127 | |
| fast path before the pure-context check | 2 | 11 | only the rows added for S3 (T026a) |
| `pc` and gas changed before the stack effect | 13 | 5,694 | |
| gas alone changed before it | 5 | 740 | GAS |
| `pc` alone changed before it | 13 | 5,679 | PC, PUSH1 to PUSH32 |
| `pc` advanced by one for every instruction | 31 | 5,123 | |
| a `baseGas` override on an eligible family | 38 | 120 | also the reflection check |
| a state-gas delta on an eligible family | 22 | 8 | also the reflection check |
| a cost outside 64 bits throws instead of having no entry | 1 | 0 | |
| a negative cost keeps an entry | 1 | 0 | |
| the mutator charges one less | 29 | 5,831 | |
| "absent" is 0, not negative | 91 | 4,830 | every other instruction throws |

Four of these change no digest row and pass every block corpus: they are why `ConstCostTableSpec` exists.

Not run, by reasoning (`beacon`, `forge`): the fast path before the static-context check is equivalent today, since
no eligible instruction overrides `availableInContext`. A table published unsafely (a `var` assigned before it is
filled, `@threadUnsafe`) has no deterministic test: the plain `lazy val` is the protection, and a review rule.

**Review of the built form** (`forge`, `beacon`: approve with changes, all applied). `ConstGas.varGas` and `calcGas`
and `StackOnlyOp`'s two transitions are now final: an override of one of them was the one wrong implementation the
tests could not see (`calcGas` is compared on four states only). A negative cost is not out of gas on the
arbitrary-precision path, as this section first said: with a cost of −1 and gas 10 the instruction runs and leaves
11. Leaving it out of the table keeps that, and no shipped schedule has one. The frame that starts at −1 gas is
fukuii's own rule: the reference clients' gas is unsigned.

## R-7 Prior decisions

Spec 021 R-17 put the per-step copy and `BigInt` gas out of its scope and named a later spec. Its Rule P (operands
read before `exec` consumes them), Rule V (checks before mutation), tracer lifetimes, "checkpoint only when the
state-gas delta is positive" and "CALL's gas word is never read through `toLong`" all still bind.
