# Contract: the word stack and the frame interfaces around it (spec 021, slice S3)

*Spec 021, Phase 1, 2026-11-07. Scope: `vm/Stack.scala`, and the parts of `vm/ProgramState.scala`, `vm/VM.scala`,
`vm/OpCode.scala` and the five stack-reading tracers that depend on it. Layout and invariants are in
[data-model.md §5–§7](../data-model.md#5-the-word-stack-vmstackscala-slice-s3), and the reasons in
[research.md R-10](../research.md#r-10-the-word-stack-against-dc-8). `Memory` (slice S4) has its own contract,
[memory.md](./memory.md).*

## 1. `Stack`: read-only accessors (pre-instruction reads; never mutate)

Depth `i`: 0 is the top. Every accessor requires `0 <= i < size`; `OpCode.execute` has already checked `delta`. Out of range an accessor reads
the word as `Zero`, as `pop(n)` on a short stack did, because a static frame asks CALL's `availableInContext` before the
underflow check. JUMP and JUMPI test their destination with `isValidIntAt` then `int31At` (`OpCode.isJumpDestinationAt`),
the same test as `isValidInt` then `toInt` on the word, without allocating it (S3 review, M7).

| Accessor | Returns | Allocates | Replaces today's |
|---|---|---|---|
| `size: Int`, `maxSize: Int` | as today | no | — |
| `peek(i): UInt256` | the word at depth i | one `UInt256` | `stack.pop(n)._1(i)` used as a peek |
| `isZeroAt(i): Boolean` | the word is zero (full word) | no | `pop…isZero` |
| `int31At(i): Int` | `toInt` semantics: the low 31 bits | no | `pop…toInt`; JUMP and JUMPI's destination |
| `isValidIntAt(i): Boolean` | the word ≤ `Int.MaxValue` | no | `pos.toBigInt.isValidInt`; JUMP and JUMPI's destination |
| `byteSizeAt(i): Int` | `byteSize` of the word | no | EXP's `varGas` |
| `addressAt(i): Address` | the low 20 bytes | one `Address` | `Address(pop…)` |
| `toSeq: Seq[UInt256]` | top first, a fresh copy | yes | as today (tracers, tests) |
| `snapshot(): Stack` | a separate `Stack` holding the live words | yes | — (tracers, tests) |

**Rule P (peek before pop).** `calcGas`, `baseGas`, `varGas`, `stateGasDelta`, `recordReadsBeforeOutOfGas`,
`availableInContext`, `address()`, `addressAndKey`, CALL's parameter, gas and target helpers, and CREATE2's salt read
use **only** this section. Row W04 checks it for every opcode of every opcode table, over the ETH builders and the
ETC (config, block) matrix.

**CALL's gas word** is read with `peek(i).toBigInt` or an unbounded compare, never with `int31At` or a `toLong`.
Before EIP-150 (ETC below 2,500,000; ETH Frontier and Homestead), `gasCap` returns the raw 256-bit request, and a
truncation would forward 5 gas for a request of 2⁶⁴+5 (row F04, forge C13).

## 2. `Stack`: mutators (`exec` and `execAndSpendGas` only)

Every mutator returns `Unit`, so a persistent-style use (`val (a, s1) = stack.pop()`, or a `push(...)` used as a
`Stack`) does not compile.

| Mutator | Effect |
|---|---|
| `pop(): UInt256` | removes and returns the top word (one `UInt256`); on an empty stack returns `Zero` and changes nothing (as today, W10) |
| `drop(n: Int): Unit` | removes n words |
| `push(word: UInt256): Unit` | copies the limbs in; ignored at `maxSize` (as today) |
| `pushInt(n: Int): Unit` (n ≥ 0), `pushZero(): Unit`, `pushBool(b: Boolean): Unit` | allocation-free pushes for PC, CALLDATASIZE, MSIZE and the compares |
| `pushBytes(src: ByteString, from: Int, len: Int): Unit` | big-endian, right-aligned. Bytes past `src`'s end read as zero, as `Program.immediate` does today (W01). Used by PUSH1..PUSH32, SHA3's digest and MLOAD |
| `dup(i)`, `swap(i)`, `exchange(i, j)` | as today's semantics, copying limbs (W02, W03) |
| `unaryInPlace`, `binaryInPlace`, `ternaryInPlace` (inline, taking an inline kernel) | apply a `UInt256Kernels` kernel to the top words and write the result into the destination slot (data-model §5.3) |
| `divModInPlace(kind)`, `addModInPlace`, `mulModInPlace`, `expInPlace` | the array kernels on the stack's own array and scratch |
| `checkpoint(n: Int): Unit`, `rollback(): Unit` | EIP-8037 only: data-model §5.4 |

**Rule V (validate before mutate).**
- An `exec` reads its operands with §1's accessors, then runs every check whose error state carries the
  pre-instruction stack, and only then calls a mutator.
- The error paths that carry a post-pop stack today keep it, by keeping today's order of operations:
  - RETURNDATACOPY's overflow: post-pop(3);
  - REVERT's `RevertOccurs` state (not a `withError`): post-pop(2);
  - the EIP-3860 initcode limit in `CreateOp.exec`: post-pop(3), plus `Zero`, then `.step()`, so pc advances on the
    halted state. For CREATE (delta 3) the stack ends 2 words shorter. For **CREATE2** (delta 4) the salt **stays
    under the `Zero`**, so the stack is also 2 shorter, not 3. The exec does `drop(3)` then `push(Zero)`, never
    `drop(delta)`.
- RP-4's table (rp4-stack-tables.md §2) lists 24 error states and the stack each returns: the 22 `withError` sites in
  `OpCode.scala`, the undefined-opcode halt at `VM.scala:329` (pre stack), and REVERT's state. Row W05 asserts all 24.

## 3. `Stack`: identity and construction

| Member | Contract |
|---|---|
| `Stack.empty(maxSize: Int = 1024)` | a new, empty stack: 16-word initial capacity |
| `Stack.of(words: UInt256*)` | bottom first, the same order as today's `push(Seq)`; for tests and fixtures |
| `equals` | value equality over the live words; ignores `maxSize` (as today) |
| `hashCode` | `toSeq.reverse.hashCode`: bottom first, the value today's `List`-backed stack returns |
| `toString` | `"Stack(" + top-first UInt256.toString (signed decimal) joined by "," + ")"` (as today) |

## 4. `ProgramState`

- `stack` is the frame's **live** stack. Every `copy` of a state shares it.
- A state value does not freeze its stack. Code that needs the pre-instruction stack after `exec` takes a `snapshot()`
  first.
- `withStack(s)` remains for installing a snapshot (the VM's tracer path) and for tests. `stepWithStack` and
  `jumpWithStack` drop their stack parameter and are renamed to say what they do: one `copy` for pc and gas.
- Since spec 039 S1 that copy is gone too. `pc` and `gas` are live: `advanceInPlace` and `jumpInPlace` assign them
  on the state an instruction runs on and return it. A `copy` snapshots both. Code that needs the pre-instruction
  `pc` or `gas` after `execute` reads them, or copies the state, first
  (`specs/039-evm-frame-hot-path/contracts/live-pc-gas.md`).

## 5. `VM.exec` and the tracers

```text
tracer.foreach(_.onStepStart(opCode, state))          // live pre-step stack, as today
state.env.tracer.foreach(_.onStepStart(opCode, state))
val traced  = tracer.isDefined || state.env.tracer.isDefined
val before  = if traced then state.withStack(state.stack.snapshot()) else state   // once, before execute
val pcBefore = state.pc; val gasBefore = state.gas        // spec 039 S1: for the TRACE and DebugTrace lines
val after   = opCode.execute(state)                       // may be `state` itself, advanced
tracer.foreach(_.onStep(opCode, before, after))         // the same `before` for both hooks
state.env.tracer.foreach(_.onStep(opCode, before, after))
```

Since B-1167 this sequence runs only for a watched frame: one with a tracer on the VM or in its environment, the
interpreter's TRACE log on, or `DebugTrace` set for its block. Any other frame runs a loop in the same method that
fetches, looks up and executes, and calls no hook; no tracer is set there, so no snapshot is owed.
`ExecPathEquivalenceSpec` holds the two loops to the same final state.

The hooks' signatures do not change. The `ExecutionTracer` contract gains these sentences:
- In `onStepStart`, `state.stack` is the live pre-step stack. It is valid during the call only, and it is read-only.
- `prevState.stack` in `onStep` is a snapshot the tracer may keep.
- `nextState.stack` is the live stack. It is valid only during `onStep` and must not be retained.
- Since spec 039 S1, `nextState` may be the frame's live state, whose `pc` and `gas` the next instruction advances:
  a tracer reads what it needs inside the hook and never stores a state. `prevState` is a copy and keeps the
  pre-instruction `pc` and `gas`. `LivePcGasRatchetSpec` fails on a tracer field that holds a `ProgramState`.
- A tracer never calls a `Stack` mutator. A grep check in `scripts/spec021/` enforces this for `vm/*Tracer.scala`, or
  a read-only view type does, and it lands with the swap (T070). The mutators are `private[vm]`, and the tracers live
  in package `vm`, so the compiler does not prevent it.
- `toSeq` returns an owned copy, and `peek(i)` and `toSeq` return `UInt256` instances independent of the stack's
  array. This is load-bearing: StructLogTracer and VmTracer keep `toSeq` results, and PrestateTracer keeps the words
  in a set. No view over the array may escape.

Five tracers read the stack (rp4-stack-tables.md §3.1):

| Tracer | Reads |
|---|---|
| StructLogTracer | the structLog `stack` column from `onStepStart` and `onUndefinedOpcode` (B-690 replaced the `toSeq` copy into `FrameSnap`); SLOAD and SSTORE's key and value from `prevState` and `nextState` |
| VmTracer | `nextState.stack.toSeq.take(alpha)` (`exPush`), error steps included; MSTORE, MSTORE8 and SSTORE from `prevState` |
| CallTracer | none in `onStepStart` since B-615 (the VM hands it the created address); SELFDESTRUCT's beneficiary from `prevState` |
| PrestateTracer | the top word of `prevState` for SLOAD, SSTORE, BALANCE, EXTCODE\* and SELFDESTRUCT, kept in a set |
| AccessListTracer | the top word of `prevState` for SLOAD, SSTORE, BALANCE, EXTCODE\* and SELFDESTRUCT; **the callee at depth 1 for CALL, CALLCODE, DELEGATECALL and STATICCALL** |

All five comply once the snapshot and the copying `toSeq` exist. The S0 trace goldens prove that `debug_trace*` and
`trace_*` output is byte-identical (DC-8). AccessListTracer (`eth_createAccessList`) has no golden, so W06 runs it.

## 6. `OpCode.execute`

1. The static-context check, then underflow, then overflow: unchanged, no mutation.
2. `calcGas(state)`. Rule P applies. On OutOfGas, `recordReadsBeforeOutOfGas` (Rule P) and return the state with the
   pre-instruction stack. Unchanged.
3. `stateGas` (Rule P). If it is > 0, `stack.checkpoint(delta)`.
4. `execAndSpendGas`: Rule V.
5. On the EIP-8037 shortfall: `stack.rollback()`, then `state.copy(gas = 0).withError(OutOfGas)` (W07). Otherwise
   unchanged.

The checkpoint is armed only here, and only when `stateGas > 0`, which is SSTORE and SELFDESTRUCT on ETH Amsterdam.
`checkpoint` overwrites any earlier one. `rollback` runs only on step 5's arm, in the same step. If `exec` throws (a
missing trie node), the frame's `Stack` is discarded with the frame, so a stale checkpoint cannot be observed. It is
never armed on ETC (F07).

**`CreateOp.execute` and `CallOp.execute`** override `execute`. They are not covered by the checkpoint, and they have
their own shortfall exits:
- `CreateOp.execute`: static, underflow, overflow and out-of-gas checks, each returning the pre stack. Then, inside
  `exec`, the EIP-3860 initcode limit (post-pop(3) plus `Zero`, §2) and the EIP-8037 shortfall, which returns the
  **pre** stack.
- `CallOp.execute`: static, underflow, overflow and out-of-gas checks, then the EIP-8037 shortfall, then the
  out-of-gas check after `chargeStateGas`. Each returns the pre stack.

They need no checkpoint because nothing is mutated before those exits:
- `CreateOp.exec` reads endowment, inOffset, inSize and CREATE2's salt by **peek**. On the 3860 arm it does `drop(3)`
  then `push(Zero)`. Before the shortfall check it mutates nothing. The drop of all `delta` words and the result push
  come only after that check, and the salt is read once by peek and consumed after it.
- CALL's `getParams` splits into a peek form, used by `varGas`, `callTarget`, `recordCallTargets`, `ownExecutionCost`
  and the `execute` checks, and a consume form for `exec`.

Fork dispatch, the opcode tables (`SpiralOpCodes` with the Bastion and Olympia Zero overlays since spec 032, `OsakaOpCodes`, `AmsterdamOpCodes` and their peers),
`forBlock` and `forTimestamp` are untouched (forge S5). Row F06's opcode-table golden, captured in S0, tests this
through S1 to S4.

## 7. `Memory`

S3 does not change `Memory`: its opcodes still pass `UInt256` offsets, read with `peek` or `pop`. Memory's interface
and its mutable representation change together in S4, under [memory.md](./memory.md) (Rules M1–M6).
