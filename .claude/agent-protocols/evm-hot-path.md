# EVM interpreter hot path: contracts and measurement

The interpreter (`vm/VM.scala` `exec`, `vm/OpCode.scala` `OpCode.execute`) runs once per EVM instruction.
Both chains share it, ETC and ETH, so every change here is consensus-critical. hive's `legacy/loopMul_*`
vectors (0.5 to 6.2 Ggas in one transaction) are the workload that exposes its per-instruction cost. This
file records what the September 2026 throughput work relies on, so that later changes neither break it nor
undo it without knowing.

## Contracts `OpCode.execute` relies on

`execute` skips two per-instruction calls because their answers are fixed by an EIP:

| Hook | Contract | Why | Enforced by |
|---|---|---|---|
| `availableInContext` | true whenever `!state.staticCtx` | EIP-214 restricts STATICCALL frames only | `OpCodeContractSpec` |
| `stateGasDelta` | zero whenever `!state.config.amsterdamEnabled` | EIP-8037 state gas starts at Amsterdam | `OpCodeContractSpec` |

`execute` asks the first only inside a static frame, and the second only from Amsterdam on. A new override
that breaks either contract is silently skipped, and `OpCodeContractSpec` then fails. `CreateOp` and
`CallOp` have their own `execute` and still ask `availableInContext` unconditionally.

## Two loops in `VM.exec`: watched and unwatched (B-1167)

`exec` asks once, as a frame starts, whether anything watches its steps (`VM.unwatched`): a tracer on the VM
or in `state.env.tracer`, the interpreter's TRACE log, or `DebugTrace` for the frame's block. An unwatched
frame runs a `while` loop that only fetches the byte, looks up the opcode and calls `execute`. A watched
frame runs the older body, one step per tail call, and asks again at each step.

- Anything new that must happen at every instruction goes inside `OpCode.execute` and inside the two
  overrides of it, `CreateOp.execute` and `CallOp.execute`, or is an `ExecutionTracer`. A line added to
  the watched loop alone does not run on block import.
- A new way of watching (another tracer slot, another debug switch) is added to `unwatched` as well, or
  the unwatched loop skips it. `ExecPathEquivalenceSpec` runs each program with no tracer, with a VM tracer
  and with an environment tracer, compares the final states, and counts the tracers' steps.
- Both loops are in the one method on purpose: a helper method per loop would add a JVM frame to every EVM
  call (`EvmStackSizeSpec`, `EvmThreadsSpec`).
- The `log.trace` call was never the cost: scala-logging checks the level before it builds the arguments.
  What the unwatched loop saves is the four `Option.foreach` hook calls, the level check and the
  `DebugTrace` lookup at each instruction.

## No ProgramState for a stack-only instruction (spec 039 S1)

`ProgramState` is a 28-field case class. Every instruction used to build at least one. Since spec 039 S1 its
`pc` and `gas` are live, as its stack and memory are (spec 021), and an instruction that only changes the
stack advances them on the state it runs on and returns that state:

- `StackOnlyOp` (the arithmetic, comparison, bitwise, PUSH, DUP, SWAP, POP and JUMPDEST families, plus
  ConstOp), a taken JUMP, both non-error arms of JUMPI, and a successful DUPN, SWAPN or EXCHANGE;
- through `ProgramState.advanceInPlace` and `jumpInPlace` only, last, after the stack effect and every check;
- never on a path that halts: an error arm returns `withError(...)`, a copy.

A `copy` snapshots `pc` and `gas`. So code that needs the pre-instruction values after `execute` reads them
first (`VM.exec`'s watched loop does), a tracer never stores a state, and a test that executes on a state
and then compares with it copies it first. The contract is
`specs/039-evm-frame-hot-path/contracts/live-pc-gas.md`.

A new instruction whose only effect is on the stack and the pc mixes in `StackOnlyOp`. One that can halt
after `execute`'s checks (as JUMP can) calls the mutator on its non-error arm only, and is then a new caller:
`LivePcGasRatchetSpec` lists the callers from the compiled classes and fails on a new one until it is added
there, with rows in `InPlaceInstructionSpec`, after a review by beacon and forge. A stack-only instruction can
never have a state-gas charge (EIP-8037): `execute` rebuilds from the pre-instruction state on that arm.

An instruction that also touches memory, storage, logs or the warm sets and then moves to the next byte mixes in
`InPlaceStepOp` (B-1268): its `effect` returns the state it was given or a copy, and the step and the charge are
assigned on that. Its rules are contract section 5b. `LivePcGasRatchetSpec` names every such instruction, so adding
the trait to one more needs the same review.

`StepDigestGoldenSpec` holds every instruction to what it did before spec 039: per-step and final-state
digests of 724 programs on sixteen chains (6,526 rows). B-1268 added 456, recorded on the v1.0.0 code before its
change; a row for a new case is always recorded on the code before the change. It is the check to run after any change to `execute` or an
instruction; `ExecPathEquivalenceSpec` shares `execute` between the two loops it compares and cannot see
such a defect. The table is never regenerated to make a change pass.

## A frame's gas is a signed 64-bit integer; costs are not (spec 039 S2)

`ProgramState.gas` is a `Long`. Every cost, fee value, `startGas`, `gasRemaining`, the EIP-8037 reservoir and
counters and every tracer record are still `BigInt`. The rules are
`specs/039-evm-frame-hot-path/contracts/live-pc-gas.md` §7; the ones that bite:

- **Compare before you charge, exactly.** `OpCode.execute` uses `!cost.isValidLong || cost.toLong > state.gas`. A
  cost that does not fit in 64 bits is more than any frame holds. Elsewhere `cost > state.gas` is fine: the gas
  widens to `BigInt`.
- **One conversion.** A `BigInt` amount reaches a frame's gas through `ProgramState.frameGas`, which throws on a
  value outside 64 bits. No bare `.toLong` on a gas amount.
- **Never a checked add or subtract on `gas`.** A CALL-family `exec` credits the child's leftover before
  `CallOp.execute` charges the instruction's cost (`exec(state).spendGas(gas)`), so above about 2^62 the running value passes 2^63 − 1, wraps, and
  the charge unwraps it. `Math.addExact` throws on valid blocks (the legacy corpus has 308 such transactions).
- **Never `Long` multiplication or division on `gas`.** `val x: BigInt = state.gas * 63 / 64` compiles and
  overflows. The 63/64 rule is `EvmConfig.gasCap`, on `BigInt`.
- **Negative gas is legal** after a halt (Amsterdam's CREATE account-charge shortfall, APPROVE's halt with memory
  expansion) and at the start of a frame given less than its intrinsic cost. `toResult` reports 0 for those halts.
- **Entry.** Blocks are bounded by the header's gas limit (the validator, and `engine_newPayload` since B-1174); an
  RPC message's gas is clamped in `CallTxBuilder` (`MaxMessageGas`), on the message, because used gas is the limit
  minus the remainder.

`FrameGasSpec` checks the conversion, the wrap and the two source rules. In tests, a frame's gas is at most
`Long.MaxValue`: the generators' default was 2^256 − 1 before S2.

## Constant costs come from a table on the config (spec 039 S3)

An instruction that is both `StackOnlyOp` and `ConstGas` (108 on Spiral and Cancun, 109 on Osaka, 110 on Amsterdam)
does not compute its cost. `EvmConfig.constGas(byte)` gives it as a `Long`, and `OpCode.execute` takes it when
`cost >= 0 && cost <= state.gas`, after its four checks. Everything else, and every out-of-gas outcome, runs
`executeMetered`, the `BigInt` path. Contract: `specs/039-evm-frame-hot-path/contracts/live-pc-gas.md` §8.

- **Being in the table is a claim about the instruction.** Its cost is `baseGasFn(feeSchedule)` and nothing else:
  no `baseGas`, `varGas`, `calcGas` or `stateGasDelta` of its own, no warm/cold part, nothing read from state. A new
  instruction that mixes in both traits joins the table by itself; `ConstCostTableSpec` then fails until its byte
  and cost are written there, which is the review point. EXP is stack-only and not constant; BALANCE and SLOAD are
  constant-gas (with a warm/cold `baseGas`) and not stack-only.
- **Negative means absent, and the guard says so.** `cost <= gas` alone is true for an absent entry in any frame
  with gas of −1 or more: the instruction would run and gain one gas. Keep `cost >= 0`.
- **The table belongs to one config instance.** A plain `lazy val` in the class body: built whole before it is
  visible, rebuilt by `copy`, from that instance's `opCodeFor` and `feeSchedule`. Do not cache it by opcode, by fee
  schedule identity or in `OpCode` (configs are rebuilt several times a transaction, and a racy cache reads as a
  cost of zero).
- **The five tiers have never changed** (1, 2, 3, 5, 8, set in `FrontierFeeSchedule`). No digest and no block
  corpus can tell a table built from the wrong schedule from a right one; only `ConstCostTableSpec`'s synthetic
  schedule can. Keep it when changing how the table is built.
- **No arithmetic on costs in `Long`.** The table holds values. A cost that does not fit has no entry and is out of
  gas on the `BigInt` path, as before.

## JIT: ProgramState's constructor must be inlined

This matters for the instructions that still build a state (memory, storage, calls, logs, every halt).
Compiled on its own, `ProgramState.<init>` is ~6 KB of machine code: each reference store carries a G1
barrier. That is over `InlineSmallCode` (2500), so C2 calls it out of line from every copy site
(`-XX:+PrintInlining`: "already compiled into a big method"). hive's `fukuii.sh` passes
`-XX:CompileCommand=inline,com.chipprbots.ethereum.vm.ProgramState::<init>`. On Temurin 25,
loopMul_d2 ran at 25.4 CPU-s without it and 18.1 CPU-s with it. Adding fields to `ProgramState` makes the
out-of-line constructor bigger still, so keep the flag wherever EVM throughput matters.

## Measuring

`scripts/bench/blockchain-test-bench.sh <BlockchainTest.json> [caseRegex] [repeat]` runs cases through
`EthereumTestExecutor` (the `BlockExecution` path, with gasUsed, receipts, state root and postState all
checked) using hive's JVM flags. It prints wall time and thread CPU time.

- Compare `cpu_seconds`, not `seconds`: on a shared 4-core machine, wall time moved ±30% with load.
- Check that `cpu_seconds` is of the size of `seconds` before trusting it. In December 2026 it read 0.45 s
  for a 10 s round (B-1172): the execution was not on the thread it samples. B-1167 then compared the
  median of six rounds in one JVM (the third argument) and the process's CPU time, A B A B.
- A/B runs: snapshot `target/scala-3.*/classes` per build and pass `MAIN_CLASSES=<dir>`. Alternate the
  runs (A B A B).
- `JDK_IMAGE=chipprbots/fukuii:latest` measures on hive's JDK (Temurin 25) via Docker.
- `JFR=<file>` records a profile. JFR attributes some allocation cost to the nearest call (for example,
  `BigInt.bitLength` under `UInt256.apply(Long)`). Treat a hotspot as real only after an A/B run confirms it.
  Two such "hotspots" were fixed and then measured at noise level, so they were not committed:
  hand-written walks in `Stack` in place of List's `drop`/`apply`, and a one-step BigInteger build in
  `UInt256.apply(ByteString)`.
