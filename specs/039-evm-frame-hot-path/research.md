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

## R-7 Prior decisions

Spec 021 R-17 put the per-step copy and `BigInt` gas out of its scope and named a later spec. Its Rule P (operands
read before `exec` consumes them), Rule V (checks before mutation), tracer lifetimes, "checkpoint only when the
state-gas delta is positive" and "CALL's gas word is never read through `toLong`" all still bind.
