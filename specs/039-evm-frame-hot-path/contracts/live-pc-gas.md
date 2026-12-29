# Contract: Live `pc` and Gas (S1)

The rules an instruction, a tracer and a test follow once `ProgramState.pc` and `ProgramState.gas` can change in
place. They sit beside spec 021's live-stack rules (`specs/021-fixed-width-uint256/contracts/word-stack.md`).

## 1. What is live

A frame's `ProgramState` has three live parts: its stack and memory (spec 021) and, from S1, `pc` and `gas`. `copy`
shares the stack and memory and **snapshots** `pc` and `gas`: a copy's `pc` and `gas` never change because the
original's did.

## 2. Who may update in place

Only these, and only on a path that does not halt:

| Instruction | Path |
|-------------|------|
| every `StackOnlyOp` | always (it never halts once `execute`'s checks passed) |
| JUMP | destination valid |
| JUMPI | condition zero, or destination valid |
| DUPN, SWAPN, EXCHANGE | immediate valid and stack deep enough |
| every `InPlaceStepOp` (B-1268, §5b) | its effect did not halt |

They do it through `advanceInPlace(pcIncrement, gasSpent)` and `jumpInPlace(dest, gasSpent)`, both `private[vm]`,
and from S3 a `StackOnlyOp` with a constant cost through `advanceInPlaceConst(pcIncrement, cost)` (§8).
The set of `InPlaceStepOp` instructions is listed by name in `LivePcGasRatchetSpec`.
Nothing else assigns `pc` or `gas`: `LivePcGasRatchetSpec` (Tier 1) reads the compiled classes and fails if any class
other than `ProgramState` refers to either setter, or if any `ProgramState` method besides the three mutators and the
constructor writes either field. `step`, `goto`,
`spendGas`, `withError` and every other method keep returning a copy.

## 3. Order inside an in-place instruction

1. `execute`'s checks (static context, stack underflow and overflow, gas).
2. The instruction's own checks (jump destination, immediate).
3. The stack effect. It reads `pc` and `gas` from before the instruction (GAS, PC, PUSHn).
4. The in-place update, last.

A halting path stops before step 3 or returns `state.withError(...)`, which copies; the live `pc` and `gas` are then
still the pre-instruction values.

## 4. Readers

- Code that needs the pre-instruction `pc` or `gas` after `execute` reads them first. `VM.exec`'s watched loop does.
- A tracer's `prevState` is a copy taken before the instruction (it already carries the stack snapshot). The state
  given to `onStepStart`, and `nextState`, may be the live state: a tracer reads what it needs inside the hook and
  never stores a state, in a field of its own or of a class nested in it.
- A test that executes on a state and then compares with it copies the state first.

## 5. What an in-place instruction may not have

Every row of §2 except `InPlaceStepOp`, which has §5b instead:

- A state-gas delta (EIP-8037) in any fork: `OpCode.execute` rebuilds from the pre-instruction state on that arm.
- An effect on memory, world, return data, logs, refund, access lists or the block access recorder.

`InPlaceInstructionSpec` runs every in-place instruction of sixteen chains (the twelve ETC eras through Stinger;
Cancun, Osaka, Amsterdam, Bogotá): it asserts a zero state-gas delta, and that the frame's memory and block-access
recorder are unchanged after the step. The other members are immutable values of the same object, which the step
returns.

## 5b. An effect, then the step in place (B-1268)

An `InPlaceStepOp` may change the memory, the block access recorder, the warm sets, storage, transient storage, logs
and the refund. Its `effect` runs first and returns a state; `pc + 1` and the charge are then assigned in place **on
the state the effect returned**.

- `effect` returns the state it was given when it changed only live parts (stack, memory, recorder), and a copy when it
  changed an immutable member. It never assigns `pc` or `gas`, and the state it returns has both from before the
  instruction.
- An effect that halts returns `state.withError(...)`, a copy, which keeps its `pc` and is charged by `spendGas`, a
  copy too. The state the instruction was given has not moved. RETURNDATACOPY is the only one that halts here.
- The state returned may be the state given. A caller, tracer or test that needs the `pc` or gas from before reads it
  before `execute` (§4), for these instructions too.
- State gas (EIP-8037): only SSTORE has a delta. Its effect always returns a copy, so when the charge cannot be met
  `OpCode.execute` still has the state from before the instruction. `execute` also restores the `pc` it read before the
  instruction on that arm.

`InPlaceInstructionSpec` runs each of them on the same sixteen chains: completion on a cold and a warm entry, out of
gas, the stack bounds, the halt inside RETURNDATACOPY, the state-gas rule and the SSTORE shortfall.

## 5c. The end of a frame, and the return from a child, in one copy (B-1268)

STOP, RETURN and REVERT (`EndOfFrameOp`), and the CALL family and CREATE/CREATE2 when their child returns
(`ProgramState.afterFailedChild`, `afterSuccessfulChild`), make one new state that holds everything the instruction
changed, the charge included. They are not in-place updates: the state the instruction was given keeps its `pc` and gas.

- A frame's last state keeps the `pc` of the instruction that ended it.
- The CALL family works out its cost once, in `execute`, from the state before the operands are consumed and the memory
  expands: its own cost, then the grant (63/64). The grant alone is sized again, after an EIP-8037 account charge.
- CREATE's grant is sized from the gas left after its own cost and that charge. The cost stays on every state it
  returns, for a tracer.
- The caller's sets are unions with the child's: a precompile's result carries none.

## 6. Frames

A frame's state is created by `ProgramState.apply` for that frame and dropped with it. No pooling, no reuse.

## 7. Frame gas as a signed 64-bit integer (S2)

In force since slice S2. `FrameGasSpec` holds the conversion, the wrap and the two source rules; the instruction-level
outcomes at 2^63−1 gas are rows of `StepDigestGoldenSpec`.

- Only the frame's gas is 64-bit. Costs, fee values, `startGas`, `gasRemaining`, the EIP-8037 reservoir and counters,
  refunds and every tracer record stay `BigInt`. No cost is added or multiplied in 64-bit.
- **Affordability first, exactly.** A charge is compared with the gas left before it is applied: either in `BigInt`,
  or as `cost.isValidLong && cost.toLong <= gas` where it is hot.
- **One conversion.** A `BigInt` operand becomes a 64-bit one through a single helper that throws when the value is
  outside the 64-bit range. `ProgramState` has no bare `.toLong` on a gas operand. The helper checks the operand's
  range only: not its sign, and never a sum.
- **Plain arithmetic on frame gas.** `gas + x` and `gas - x` are unchecked. A CALL-family instruction credits the
  child's leftover and charges its own cost in one expression, whose running value may wrap; the net is exact.
  It fits because a credit only returns gas this frame already paid: `gas + stateGasFromGasLeft` never exceeds its
  value at frame entry, at most the transaction's gas limit. (On Amsterdam the net may exceed the gas before the
  instruction, when a child's EIP-8037 refill is merged; it is not bounded by that.) Between that credit and that
  charge nothing may compare frame gas, widen it to `BigInt` or render it. `Math.addExact` and `subtractExact` are
  wrong here.
- **Negative values are legal** at the start of a frame given less than the intrinsic cost. (Until B-1179 also after
  CREATE or CREATE2's account-charge shortfall on Amsterdam and after APPROVE's halt with memory expansion: both now
  end the frame at 0, by not charging the instruction's cost after the halt has forfeited the gas.)
- **No 64-bit multiplication or division on frame gas** in `vm/`: `state.gas * 63 / 64` compiles and overflows. The
  63/64 rule stays in `EvmConfig.gasCap`, on `BigInt`.
- **Entry.** A frame's start gas is at most 2^63−1: the header validator and, from B-1174, `engine_newPayload` bound
  blocks; RPC entry points clamp the message's gas limit, not the frame's (`CallTxBuilder.MaxMessageGas` for the call,
  estimate, access-list and trace methods; `eth_simulateV1` has its own budget of 50,000,000 a call).

## 8. Constant costs as 64-bit (S3)

- **The table.** `EvmConfig` holds a lazily built array of 256 signed 64-bit entries, indexed by opcode byte. It is
  built once per configuration instance, completely, before anything can read it, from that instance's own
  `opCodeFor` and `feeSchedule`; a `copy` of the configuration builds its own. Nothing outside `vm/` reads it.
- **Who is in it.** An instruction that is both `StackOnlyOp` and `ConstGas`, whose cost is `baseGasFn(feeSchedule)`
  and nothing else. `ConstGas` makes `varGas` and `calcGas` final, and `StackOnlyOp` its two transitions, so that
  stays true. Its entry is that cost when it is within 0..2^63−1. Every other byte, and a cost outside that range,
  is absent (a negative entry) and keeps the arbitrary-precision path's behaviour.
- **The fast path** in `OpCode.execute` comes after the static-context, pure-context, underflow and overflow checks,
  in that order, and is taken only when the entry is present and affordable: `cost >= 0 && cost <= gas`. It runs the
  stack effect, then advances `pc` and subtracts the cost (§3's order). Computing the charge reads no fee value and
  builds no state (the stack effect itself may: GAS reads `G_base`, a constant instruction builds its word).
- **Everything else is unchanged.** An absent entry, an unaffordable cost and every instruction that is not eligible
  take the arbitrary-precision path of §7, which decides out of gas, sets the halted state's cost and records what
  EIP-7928 asks. The fast path never halts.
- **No cost arithmetic in 64-bit.** The table holds values, read once each; no sum, product or quotient of costs is
  computed in 64-bit anywhere. `FeeSchedule` fields and precompile prices stay arbitrary-precision.
- JUMP, JUMPI, EXP, DUPN, SWAPN and EXCHANGE are not in the table.
