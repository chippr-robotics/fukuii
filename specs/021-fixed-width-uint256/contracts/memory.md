# Contract: the per-frame mutable `Memory` (spec 021, slice S4; G-6, FR-012)

*Spec 021, Phase 1, 2026-11-07; amended at RP-5 (T081, 2026-12-03) with beacon's B1–B12 and forge's forge-1 to
forge-7 ([rp5-memory-tables.md](../rp5-memory-tables.md) §5–§7). Scope: `vm/Memory.scala` and its callers in `vm/OpCode.scala`, `vm/ProgramState.scala`,
`vm/VM.scala`, `vm/ExecutionTracer.scala`, `vm/StructLogTracer.scala` and `vm/VmTracer.scala`. Layout and invariants
are in [data-model.md §8](../data-model.md#8-memory-the-per-frame-mutable-buffer-vmmemoryscala-slice-s4-research-r-11).
The reasons are in [research.md R-11](../research.md#r-11-mutable-memory-slice-s4-g-6-fr-012).*

## 1. What does not change (FR-012)

- **Gas.** Memory-expansion gas, its 2³¹−1 cap (`MaxMemory`), the out-of-gas sentinel and the unbounded size
  arithmetic in `calcMemCost`, `wordsForBytes` and MCOPY's gas. S4 edits none of these; S2 owns them.
- **Bytes.** Every byte read and written, the zero fill, and `size` (unrounded; MSIZE rounds it at use). Checked by
  the GT-2 differential against `vm.oracle.ImmutableMemory`.
- **The lazy zero tail.** Bytes past the highest write are never allocated, and escaped regions use zero-page views
  for them (`randomStatetest94`, `static_Call1MB1024Calldepth`; rows M07 and M08).
- **Identity.** `equals`, `hashCode` and `toString` keep their content semantics (M12).

## 2. API (all offsets and sizes are `Int`; see Rules M1–M3)

| Member | Mutates | Contract |
|---|---|---|
| `Memory.empty: Memory` | — | a new, empty buffer for one frame. No array until the first write |
| `size: Int` | no | the EVM memory size in bytes, unrounded |
| `loadWordInto(offset, stack)` | `size` | 32 bytes, big-endian, into a new top slot of `stack`; zeros past `written` |
| `storeWordFrom(offset, stack, depth)` | yes | the word at `depth` as 32 big-endian bytes |
| `storeByte(offset, b)` | yes | MSTORE8 |
| `write(offset, src: ByteString)` | yes | an empty `src` is a no-op (M01). The CALL output write-back uses it with `min(outSize, len)` bytes and **no padding**: the rest of the out region is untouched (B8) |
| `writePadded(offset, size, src, from, len)` | yes | writes `src[from, from+len)` clipped to `size`, then **writes zeros** over the rest of `[offset, offset+size)` (M14) |
| `move(dst, src, n)` | yes | memmove semantics (EIP-5656); n = 0 is a no-op (M05) |
| `copyOut(offset, n): ByteString` | **no** | an **owned** copy of the overlap with `[0, written)`, plus zero-page views; n = 0 → empty (M02) |
| `view(offset, n): ByteString` | **no** | a **read-only view** of `buf` for the overlap with `[0, written)`, plus zero-page views; no copy. Used for CALL-family input, valid only for the duration of `vm.call` (Rule M7), and for in-step reads that keep nothing (CallTracer's CREATE2 address, B2). Never full-length, by the capacity invariant (B7) |
| `hashRegion(offset, n): Array[Byte]` | **no** | Keccak-256 of the region, with the zero tail streamed (SHA3, M08) |
| `expand(end)` | `size` | `size = max(size, end)`. Callers skip it for a size-zero region (M04) |
| `snapshot(): Memory` | no | an independent `Memory` with a copy of `[0, written)` and the same `size`. For tests only; `VM.exec` takes none (§4) |
| `equals`, `hashCode`, `toString` | no | content semantics, as today (M12) |

## 3. Rules

- **Rule M1.** A word becomes an `Int` offset or size only after `calcGas` has charged for the region, and only with
  `toInt`'s low-31-bit semantics. Part A §3's T01–T05 invariants hold unchanged.
- **Rule M2.** Size-zero tests read the **full word** (`Stack.isZeroAt`), never the truncated `Int`.
- **Rule M3.** No memory read or write is moved ahead of the gas check.
- **Rule M4 (escape: copy only what is paid for).** An owned copy (`copyOut`) is made only where something pays per
  byte of that escape: the operation's gas, or an opt-in trace mode. Pre-EIP-3860 initcode is the one stated
  exception. Each copy has a reason: **(A) aliasing**, the producing frame is alive and will write its
  buffer again; or **(R) retention**, the producing frame is dead, and a view would pin its whole buffer for as long as
  the bytes live.
  - CREATE/CREATE2 initcode (A). From ETH Shanghai and ETC Spiral EIP-3860 pays 2 per word. **Before EIP-3860 nothing
    pays per byte**, and the copy is accepted on go-ethereum and core-geth parity, with its bound stated in RP-5 §1.3
    (B11; forge's ruling, RP-5 §7.2). It is owned on every fork of both chains;
  - RETURN and REVERT data (R). No later optimisation may turn them into views (B12);
  - LOG data (A);
  - precompile output (A), in the VM wrapper (Rule M7);
  - `InternalTransaction.data` (A), under `traceInternalTransactions` only, before the output write-back (B4);
  - what a tracer keeps: VmTracer's `exMem` (A, B3) and CallTracer's kept `input` (B5), copied by the tracer.
    StructLogTracer renders in-step and keeps only `String`s.

  CALL-family input is **not** copied: a CALL's gas does not depend on its input size, so a per-call copy is a DoS
  (forge R1-a; M15 (c)). It is passed as a `view` (Rule M7). RP-5's escape table states, per site, view or owned copy,
  and what pays for each owned copy.
- **Rule M5 (commit).** Region reads (`copyOut`, `view`, `hashRegion`) never change `size`. MLOAD's `loadWordInto`
  expands within its own step, as today, because it has no failure path after its gas check (M13). An opcode calls `expand` or writes at exactly the points where
  today's code attaches the expanded `Memory` to the state it returns, on each outcome:
  - CREATE: initcode `copyOut` before `vm.create`; `expand` on every caller-visible outcome, after the EIP-3860 check
    **and** the EIP-8037 shortfall check (B6);
  - CALL: in and out on every outcome, with the output written only on success or revert;
  - the copy opcodes: after their checks.

  **Every reader of `state.memory.size` inside an `exec` sees the pre-expansion size (B1, Critical).** In this tree
  that is CALL's `calcStartGas` (`OpCode.scala:1720` at T090; `:1696` at S3's tip), whose memory term sets the 63/64 cap of the gas forwarded to the
  child. It runs before any `expand` or write in the step, or takes a `size` captured at the start of `exec`.

  A path that fails a check before writing leaves `size` and the bytes as they were (M10, FR-012). The paths that halt
  their own frame are trace-visible only; the consensus-visible ones are CALL's and CREATE's outcomes in the caller.
  RP-5's table (§2) lists every path.
- **Rule M6 (ownership).** One buffer per frame, shared only by that frame's `ProgramState` copies; never pooled.
  No frame writes another frame's buffer. A child frame receives its input as a read-only `view` (Rule M7), and
  everything else as owned copies.
- **Rule M7 (the CALL-input view).**
  - A `view` is valid for the duration of `vm.call`: the caller is suspended, and by Rule M6 nothing writes its
    buffer.
  - The callee only reads it. CALLDATACOPY copies into the callee's own buffer.
  - Where the input outlives the call, an owned copy is taken at that point:
    - `InternalTransaction.data`, under `traceInternalTransactions` (default off), taken before the output write-back
      (B4);
    - `onCallEnter`'s `input` is passed as the view; **the tracer that keeps it copies it** (CallTracer). No VM-side
      copy is made for tracers: it would make `debug_trace*` of a CALL loop O(input) per CALL (B5).
  - **A precompile failure keeps the view** (S4 review, N2): `PreCompiledContractFail(this, input)` holds the input
    view, and is read only inside `vm.call`, by `onCallExit`'s error text in its `finally`; `CallOp` and `CreateOp`
    compare the error and drop it, and a top-level failure's input is the transaction's data, not memory. It is not
    copied, because a failing precompile costs constant gas whatever its input size: a copy there would be the
    per-call O(input) copy this rule rejects for CALL input.
  - **Precompile output is always owned.** The VM's precompile-call wrapper copies `returnData` before it leaves
    `vm.call`. The identity precompile returns its input, and without the copy RETURNDATA would alias the caller's
    buffer (M15 (a)), and before Byzantium and Atlantis the CALL output write-back would copy the buffer into itself
    (forge-3). NG-6 holds: the copy is in the wrapper.
  - No consumer of a view or of any memory-derived `ByteString` writes into an array obtained with `toArrayUnsafe`.
    RP-5's audit (§4) found none in `vm/`, the precompiles and their crypto calls. The capacity invariant
    `buf.length > written` (B7) makes it hold by construction: no view of `buf` is full-length, so `toArrayUnsafe`,
    `compact`, `asInputStream` and `++` never expose `buf`.

## 4. `ProgramState`, `VM.exec` and the tracers

- `ProgramState.memory` is the frame's live buffer. `withMemory(m)` stays, for tests.
- **No pre-step memory snapshot** in `VM.exec`, and no `readsPreStepMemory` member (RP-5 §3.2, B9). No tracer needs
  one: StructLogTracer reads memory in `onStepStart` (since B-026, #2077), and no tracer reads `prevState.memory`.
- The rules, in `ExecutionTracer`'s scaladoc next to the stack rules:
  1. `onStepStart`: `state.memory` is the live buffer, exactly the pre-step memory; read-only, valid during the call. A
     tracer renders it or `copyOut`s what it keeps before returning (M11).
  2. `onStep`: `nextState.memory` is the live post-step buffer, read through `copyOut` during the call; VmTracer's
     MSTORE and MSTORE8 reads comply (B3). `prevState.memory` is **the same live buffer** (`before` replaces only the
     stack), so it is post-step, and a tracer must not read it.
  3. `onCallEnter`'s `input` may be a view of the caller's buffer, valid during the call; a tracer that keeps it copies
     it. `onCallExit`'s `output` is always owned.
- Rule 2 is enforced by a check in `scripts/spec021/` that fails on `prevState.memory` or `before.memory` in
  `vm/*Tracer.scala`.
- CallTracer reads no memory for CREATE2: since B-615 (#2233) the VM hands it the address, worked out from the
  paid-for initcode. (S4 had made its `onStepStart` read a non-expanding `view`, guarded by
  `calcMemCost(size, offset, size) <= state.gas`, B2.)

## 5. Not in this contract

- No buffer pool.
- No off-heap memory.
- No change to `crypto/`: SHA3 copies the stored prefix into the digest input as today.
- No change to precompiles (NG-6). They receive a view as input, and the VM wrapper owns their output.
