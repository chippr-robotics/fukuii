# VM-009: Fixed-width UInt256 on four `Long` limbs

**Status**: Accepted (S1 and S2, 2026-12-01; S3, 2026-12-03; S4, 2026-12-03).

**Date**: December 2026

**Deciders**: Chippr Robotics LLC Engineering Team (spec 021; reviews by forge, beacon and mithril)

**Spec**: [`specs/021-fixed-width-uint256/`](https://github.com/chippr-robotics/fukuii/tree/staging/specs/021-fixed-width-uint256). The research is in
`research.md` (R-1 to R-17), the layout and kernels in `data-model.md`, and the gates in `quickstart.md`.

## Context

Every EVM word was a `UInt256` wrapping a Scala `BigInt`. That is a `java.math.BigInteger`: an object, an `int[]`
magnitude and a sign. Every arithmetic opcode, stack push, codec and gas computation allocated one or more of them,
and every opcode reduced its result mod 2²⁵⁶ with another `BigInteger` operation. GT-1, the allocation profile of
import on ETC and ETH, ranked these words among the largest sources of interpreter allocation.

A word is exactly 256 bits. A fixed-width representation gives every result directly, with no reduction and no
variable-length magnitude. go-ethereum (holiman/uint256), Nethermind and Besu all use four 64-bit limbs.

Constraints that shaped the design:

- **Byte-identical consensus.** Every EVM-visible result, every codec byte and `hashCode`/`equals` must match the
  `BigInt` class exactly, on ETC (block-number forks) and ETH (timestamp forks).
- **The same public API.** About 300 files use `UInt256`. The swap had to happen behind the existing members.
- **No closures and no lazy vals** on the hot path (DC-5), so the type stays inside spec 019's RISC-V guest subset.
- **`BigInt` only at the declared boundaries** (DC-3): `toBigInt`, `apply(BigInt)`, the storage trie and the
  fenced conversions.

## Decision

### 1. The representation (R-1)

`final class UInt256 private[domain] (w0: Long, w1: Long, w2: Long, w3: Long)`, little-endian: the value is
Σ unsigned(wₖ)·2⁶⁴ᵏ. The limbs are `private[ethereum]`, so the kernels and, from S3, the word stack can read them. There is
no array inside the value, and the shared constants (`Zero`, `One`, `MaxValue`) are single instances.

### 2. One algorithm source for both forms (R-1, data-model §2)

The arithmetic lives once, in `domain/UInt256Kernels.scala`:

- **Inline kernels** cover add, sub, truncated mul, the bitwise operations, negate, the shifts, SIGNEXTEND, BYTE and the
  comparisons. Each is an `inline def` over limbs with an `inline` continuation that receives the four result limbs.
  `UInt256` passes `new UInt256(_, _, _, _)`; S3's word stack will pass four array stores. Scala 3 beta-reduces the
  continuation at the call site, so no closure exists at run time. `scripts/spec021/check_no_closures.sh` checks
  this on the bytecode, in the required CI job.
- **Array kernels** cover DIV, SDIV, MOD, SMOD, ADDMOD, MULMOD and EXP. They are ordinary methods over one
  fixed scratch array of 26 limbs (RP-2): the normalised dividend, divisor, quotient and product areas.
  - Division is Knuth's Algorithm D on 64-bit digits (R-3).
  - MULMOD reduces the full 512-bit product, and ADDMOD keeps the 257th bit (R-4).
  - EXP squares and multiplies in Z/2²⁵⁶ with no wide intermediate (R-2).

### 3. Semantics that changed on purpose

- **`/` is retired** (D1). It is kept as a `@compileTimeOnly` stub, so a leftover `a / b` cannot resolve through the
  implicit conversion to `BigInt./`. Callers use `div`, which gives `Zero` for a zero divisor, as the EVM does.
- **The shift members give EIP-145's result for shifts of 256 or more** (D2): `Zero`, or the sign fill for `sshift`.
  The old members read the shift through `toInt`. The opcodes already guarded this, so consensus is unchanged. Members
  and opcodes now share one predicate, `isWideShift`.
- **`derives CanEqual` was dropped**, because it compiled to a lazy val (R-7). There is no `given Ordering`.

### 4. What stays `BigInt` (R-8, R-15)

The storage trie (`MerklePatriciaTrie[BigInt, BigInt]`) and `Storage.load`/`store` are out of scope. SLOAD and
SSTORE convert each word once per method instead of once per use, and `BlockAccessRecorder.slot` keeps the `UInt256`.
Gas stays `BigInt` too (DC-3): `calcMemCost` returns a `BigInt`, and its out-of-gas sentinel is one precomputed value.
`scripts/spec021/check_uint256_bigint.sh` keeps every other `BigInt` use inside the allow-list. Since S2 it also
fences the opcode bodies from `UnaryOp` to `CLZ`, exempting only the `FeeSchedule => BigInt` type and a gas method's
signature line, never a method body. A text check cannot see an implicit conversion (`v.bitLength` on a word
compiles to `uint256ToBigInt` with no name in the source), so `scripts/spec021/check_opcode_no_bigint.sh` reads the
compiled opcode classes with `javap` as well, in the required CI job.

### 5. S2: the hot paths read the limbs (RP-3)

S2 removed the `BigInt` round trips that S1 left on the paths every block runs. The design was signed at RP-3 by
forge (C9, C11, C12) and beacon before any code.

- **New members:** `isValidInt`, `isNegative` (`w3 < 0L`), `numberOfLeadingZeros` and `toHexQuantity`. Each matches
  the expression it replaces on 10⁷ generated cases.
- **`calcMemCost`** takes the operands as words. A zero size is tested first, and an operand counts as ≥ 2³¹ only
  through `!isValidInt`. MCOPY passes `max(dst, src)` and `size`, so an end offset is never wrapped into a word.
- **`wordsForBytes`** has a `Long` path that cannot overflow (no signed `(n + 31) / 32`), and a `Long` overload, so
  an `Int` argument resolves by widening instead of through `int2UInt256`. The `BigInt` overload stays.
- **JUMP/JUMPI and BLOBHASH** test `isValidInt` before `toInt`, so a word above 2³¹ can never alias a small one.
- **Tracers:** structLog stacks and vmTrace pushes render with `toHexQuantity`: lowercase, inner limbs padded to 16
  digits. Every trace golden is byte-identical.
- **`toSign`, `Modulus` and `MaxSignedValue` are gone**; `isNegative` and the sign bit replace them.

### 6. S3: the word stack (RP-4)

S3 replaced the `List[UInt256]` stack with a mutable word stack. The design was signed at RP-4 by beacon (conditions
1–10) and forge (forge-1 to forge-6) before any code; `rp4-stack-tables.md` holds the 64 pop sites, the 24 error
states and the tracer contract they were checked against.

- **Layout:** one `Array[Long]`, four limbs per slot, slot 0 the bottom; 16 words at first, doubling to at most
  `maxSize` (1,024 words, 32 KiB). Growth instead of a preallocated 32 KiB, because pre-EIP-150 ETC makes 1,024-deep
  recursion cheap and every frame owns a stack.
- **Mutable and shared:** every copy of a frame's `ProgramState` holds the same stack, and `exec` changes it in place.
  The mutators are `private[vm]` and return `Unit`, so the old persistent style does not compile.
- **Rule P:** gas functions, `availableInContext`, the EIP-7928 pre-OOG reads and CALL's helpers only peek. CALL's
  parameters split into a peek form and a consume form for `exec`; its gas word is read whole (`toBigInt`), never
  truncated, because before EIP-150 the raw request is the charge (forge C13).
- **Rule V:** `exec` reads, runs every check whose error carries the pre-instruction stack, then mutates. JUMP,
  JUMPI, EIP-8024's ops and CREATE's preflight therefore peek first. The two error paths that have always returned a
  popped stack keep it: RETURNDATACOPY's overflow and REVERT; and EIP-3860's initcode limit stays post-pop(3) plus a
  zero, so CREATE2's salt remains under it, as the new `create2-initcode-limit` golden pins.
- **The one failure after a mutation:** EIP-8037's state-gas shortfall follows `exec`. `OpCode.execute` checkpoints
  the operands when the state-gas delta is positive (SSTORE and SELFDESTRUCT from Amsterdam) and rolls back on that
  arm only. It is never armed on ETC, whose delta is zero in every era (F07).
- **Tracers:** `VM.exec` gives tracers a snapshot of the pre-step stack as `prevState`, once, only when a tracer is
  set. `toSeq` and `peek` return owned words, which is what makes the words StructLogTracer, VmTracer and
  PrestateTracer keep safe. A script check (`check_tracer_no_mutator.sh`) keeps tracers from calling a mutator.
- **In-place arithmetic:** the 26 arithmetic opcodes run `UInt256Kernels` on the stack's slots, the heavy ones on
  the stack's own scratch; PUSHn writes its bytes straight into a slot; DUP, SWAP and EXCHANGE copy limbs. Each
  opcode keeps its value-level `f` as the definition the in-place kernel is tested against.

### 7. S4: mutable memory (RP-5)

S4 replaced the immutable `Memory`, which copied its whole stored prefix on every store, with a per-frame mutable
buffer. The design was signed at RP-5 by beacon (B1–B12) and forge (forge-1 to forge-7) before any code;
`rp5-memory-tables.md` holds the 14 escape sites, the path table (every memory-touching outcome on the ETH forks and
the ETC eras), the tracer capability and the `toArrayUnsafe` audit.

- **Layout:** `buf`, `written` and `size`. No array until the first write; growth to `max(end + 1, len + len/2, 1024)`,
  so `buf.length > written` always and no view of `buf` is ever the whole array (B7): Pekko's `toArrayUnsafe`,
  `compact`, `asInputStream` and `++` can never hand `buf` out. The lazy zero tail and the shared zero page stay, so a
  paid-for gigabyte of never-written memory still costs no heap (`randomStatetest94`, `static_Call1MB1024Calldepth`).
- **Commit order:** every memory site reads without expanding, then commits `expand` or a write where the immutable
  code attached the expanded memory (Rule M5), so every failure path leaves `size` and the bytes it left before.
  CALL fixes its forwarded gas from the pre-step size before anything expands (B1): its 63/64 cap depends on it, from
  EIP-150 on both chains. CREATE expands only on the outcomes the caller sees, after the EIP-3860 and EIP-8037 checks.
- **Escapes:** an owned copy only where something pays per byte, or where the bytes are retained: initcode (on every
  fork of both chains; before EIP-3860 nothing pays per byte, accepted on go-ethereum and core-geth parity), LOG data,
  RETURN and REVERT data (retention: no later change may make them views), a precompile's output (copied in the VM's
  wrapper; the identity precompile returns its input), and, under internal-transaction tracing, the recorded input,
  taken before the output write-back. CALL-family input is a **view**, valid for the duration of the call: a CALL costs
  a constant, so a per-call copy would make a CALL loop copy O(input) per call, a liveness DoS no other gate sees.
- **Word transfer and in place:** MLOAD and MSTORE move limbs between the buffer and the stack's slot (`loadWordInto`,
  `storeWordFrom`); MCOPY is memmove (`move`); the copy opcodes write the overlap and then zeros (`writePadded`); SHA3
  hashes the stored prefix and streams the zero tail (`hashRegion`). The CALL output write-back writes `min(outSize,
  len)` bytes with no padding.
- **Tracers:** no memory snapshot. StructLogTracer reads the live pre-step buffer in `onStepStart`; VmTracer reads
  `nextState.memory` with `copyOut` in `onStep`; CallTracer reads no memory for CREATE2 (the VM hands it the address, B-615)
  and copies the `input` it keeps. `prevState.memory` is the same live buffer as `nextState.memory`, so no tracer reads
  it (`check_tracer_no_prestate_memory.sh`).

### 8. What comes next

- The final GT-3 and GT-4 records and spec 021's closure (tasks T100–T104).

## Consequences

**Positive**

- A word is one object of four `Long`s with no magnitude array. The cheap operations allocate only their result.
- The heavy operations allocate one scratch array per call, with no `BigInteger` intermediates.
- No closure and no lazy val in `UInt256`/`UInt256Kernels`, checked on the bytecode in the required CI job.
- The type is ready for the word stack, because the kernels already write to an arbitrary destination.
- S3: an arithmetic opcode, DUP, SWAP or PUSH allocates nothing on the stack. The word stack is checked for closures,
  `BigInt` and fence placement in CI like the type.

**Negative / costs**

- About 650 lines of kernel code replace `BigInteger`. They are covered by:
  - GT-2, the differential suite: every operation against the `BigInt` oracle, at 10⁷ cases per operation in the
    full run, plus the named edge rows;
  - mutation checks on the division kernels.
- `sdiv`, `smod` and `*` compile to more than HotSpot's 325-byte inline limit. This is recorded for S2's measurement;
  it is not a defect.
- **The release rule:** staging is not released between S1 and S2. S1 alone adds a scratch allocation on paths
  that S2 removes, so S1 is not released on its own.
- S2's allocation budgets (T045) are per-thread byte counts from `ThreadMXBean`, not a heap histogram, because other
  threads in the test JVM make a whole-heap count unstable.
- S3: a state value no longer freezes its stack. Code that needs the stack from before a step after it takes a
  `snapshot()`: the VM does for tracers, and the vm tests do (snapshot-before-execute).
- S3: a tracer now pays for the words it keeps. The `List` stack lent it the `UInt256`s the opcodes had allocated;
  the word stack holds limbs, so `toSeq` builds owned words (a structLog stack word: 359 bytes, from S2's 328). The
  opcodes no longer allocate them, traced or not.
- S3: the heavy kernels' scratch is now one per frame instead of one per operation, allocated on the frame's first
  heavy operation and reused without clearing; T029 showed a garbage-filled scratch gives the same results.
- S4: a state value no longer freezes its memory either; tests that compare a state before and after a step take
  `memory.snapshot()` first. A test that builds an expected memory uses `MemoryTestOps` (snapshot, then change).
- S4: before EIP-3860, a CREATE now copies its initcode (O(initcode), paid by nothing per byte), where the immutable
  slice was O(1). The bound per block is in `rp5-memory-tables.md` §1.3; the window is closed history on every live
  chain, and replay of it is what S8 measures.
- S4: a CALL's input is a view, so whatever keeps it must copy it. Three places do (internal-transaction tracing,
  CallTracer, the precompile wrapper), each pinned by a row that fails when its copy is removed.

## Validation

- **GT-2:** 0 differences against the `BigInt` oracle, at 10⁷ cases per operation (64 operations in S1). S2's
  new members add 10⁷ cases each, also with 0 differences.
- **S2 allocation:** on small operands `calcMemCost`, `wordsForBytes` and the JUMP check allocate nothing, and a
  structLog stack word costs 328 bytes, down from 2,985.
- **S3 allocation:** ADD, MUL, DIV, MULMOD, EXP, SHL, DUP1, SWAP1 and PUSH32 allocate 0 bytes on the stack, per
  step, against S2's 96 to 656 bytes for the same balanced sequences (`WordStackAllocationSpec`).
- **S3 stack-vs-value:** each in-place kernel against its `UInt256` member at 10⁷ cases per operation, and the
  word stack against the old `Vector` model over random operation sequences; the pins W01–W10 of data-model §9, the
  ETC (config, header) matrix included, and every trace golden byte-identical.
- **S4 memory:** the memory differential against `vm.oracle.ImmutableMemory` (S3's class, verbatim): 10⁶ generated
  operation sequences, 32.5 million operations, 0 differences (22 minutes on 4 cores), with the heap bound (capacity
  > written, ≤ 1.5 × written + 1 KiB) checked after every operation; `randomStatetest94` and
  `static_Call1MB1024Calldepth` pass under a 512 MB heap; the rows M01–M15 on the ETH forks and the ETC eras, including the CALL forwarded-gas
  pin (B1) and the receipt bytes and receipts root of a pre-Atlantis LOG; every trace golden byte-identical. With
  1 MiB written, MSTORE, MSTORE8 and MLOAD allocate 160 bytes per operation over a JUMPDEST (MSTORE was 1,048,904),
  and a warm CALL allocates the same bytes with a 1 KiB or a 1 MiB input.
- **beacon:** an independent model of go-ethereum's uint256 semantics on 300,000 generated cases, with 0
  failures. It also built inputs that force the D3 correction, the D6 add-back and the r̂ overflow, and broke each
  branch on purpose to show the inputs reach it.
- **GT-3:** the import differentials on Mordor 0–10M (P-2), ETC mainnet 0–5.1M (P-3), the ETC head window (P-6) and
  the ETH ranges, signed by forge for ETC and beacon for ETH, and recorded in `research.md` §B row 13. S2 adds T056 (the same
  import differentials) and T057 (throughput within 10% of pre-S1).

## References

- `specs/021-fixed-width-uint256/` (spec, plan, research, data-model, quickstart, tasks)
- holiman/uint256 (go-ethereum), the reference semantics for every EVM operation
- D. E. Knuth, *The Art of Computer Programming*, Vol. 2, §4.3.1, Algorithm D
- [VM-007](VM-007-eip-161-noemptyaccounts-fix.md) for the ADR format
