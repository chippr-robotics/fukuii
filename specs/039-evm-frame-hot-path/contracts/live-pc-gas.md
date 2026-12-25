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

They do it through `advanceInPlace(pcIncrement, gasSpent)` and `jumpInPlace(dest, gasSpent)`, both `private[vm]`.
Nothing else assigns `pc` or `gas`: `LivePcGasRatchetSpec` (Tier 1) reads the compiled classes and fails if any class
other than `ProgramState` refers to either setter, or if any `ProgramState` method besides the two mutators and the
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

- A state-gas delta (EIP-8037) in any fork: `OpCode.execute` rebuilds from the pre-instruction state on that arm.
- An effect on memory, world, return data, logs, refund, access lists or the block access recorder.

`InPlaceInstructionSpec` runs every in-place instruction of fifteen chains (the eleven ETC eras through Stinger;
Cancun, Osaka, Amsterdam, Bogotá): it asserts a zero state-gas delta, and that the frame's memory and block-access
recorder are unchanged after the step. The other members are immutable values of the same object, which the step
returns.

## 6. Frames

A frame's state is created by `ProgramState.apply` for that frame and dropped with it. No pooling, no reuse.
