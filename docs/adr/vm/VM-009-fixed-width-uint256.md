# VM-009: Fixed-width UInt256 on four `Long` limbs

**Status**: Accepted (S1, 2026-12-01). S2 to S4 are planned; this record is extended when each lands.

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

The storage trie (`MerklePatriciaTrie[BigInt, BigInt]`) and `Storage.load`/`store` are out of scope. S2 converts
each word once per method instead of once per use. `toSign` stays behind a DC-3 fence until S2 removes its last
callers, and `scripts/spec021/check_uint256_bigint.sh` keeps every other `BigInt` use inside the allow-list.

### 5. What comes next

- **S2 (T-005)** removes the hot `BigInt` round trips that remain: `calcMemCost` typed on `UInt256`, `wordsForBytes`,
  SLOAD/SSTORE, JUMP, BLOBHASH, CLZ and the tracers. The design is signed off at RP-3 before any code.
- **S3: the word stack.** It is a mutable `Array[Long]` of four limbs per slot, growing to at most 32 KiB at
  depth 1,024. Opcodes read and write slots through the same inline kernels, so a word allocates only where it escapes.
- **S4: mutable `Memory`.** It is a per-frame growable byte buffer that removes today's copy on every store; only
  slices that escape the frame are copied (R-11).

## Consequences

**Positive**

- A word is one object of four `Long`s with no magnitude array. The cheap operations allocate only their result.
- The heavy operations allocate one scratch array per call, with no `BigInteger` intermediates.
- No closure and no lazy val in `UInt256`/`UInt256Kernels`, checked on the bytecode in the required CI job.
- The type is ready for the word stack, because the kernels already write to an arbitrary destination.

**Negative / costs**

- About 650 lines of kernel code replace `BigInteger`. They are covered by:
  - GT-2, the differential suite: every operation against the `BigInt` oracle, at 10⁷ cases per operation in the
    full run, plus the named edge rows;
  - mutation checks on the division kernels.
- `sdiv`, `smod` and `*` compile to more than HotSpot's 325-byte inline limit. This is recorded for S2's measurement;
  it is not a defect.
- **The release rule:** staging is not released between S1 and S2. S1 alone adds a scratch allocation on paths
  that S2 removes, so S1 is not released on its own.

## Validation

- **GT-2:** 0 differences against the `BigInt` oracle, at 10⁷ cases per operation (64 operations).
- **beacon:** an independent model of go-ethereum's uint256 semantics on 300,000 generated cases, with 0
  failures. It also built inputs that force the D3 correction, the D6 add-back and the r̂ overflow, and broke each
  branch on purpose to show the inputs reach it.
- **GT-3:** the import differentials on Mordor 0–10M (P-2), ETC mainnet 0–5.1M (P-3), the ETC head window (P-6) and
  the ETH ranges, signed by forge for ETC and beacon for ETH, and recorded in `research.md` §B row 13.

## References

- `specs/021-fixed-width-uint256/` (spec, plan, research, data-model, quickstart, tasks)
- holiman/uint256 (go-ethereum), the reference semantics for every EVM operation
- D. E. Knuth, *The Art of Computer Programming*, Vol. 2, §4.3.1, Algorithm D
- [VM-007](VM-007-eip-161-noemptyaccounts-fix.md) for the ADR format
