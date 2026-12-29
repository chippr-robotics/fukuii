# Data model: Fixed-Width UInt256 and the word stack (spec 021, Phase 1)

*Written 2026-11-07 by `beacon`. Decisions are argued in [research.md](./research.md) (R-n); the public surfaces are in
[contracts/uint256-api.md](./contracts/uint256-api.md) and [contracts/word-stack.md](./contracts/word-stack.md).
Row IDs are listed in §9: E, C and O from GT-1 part A; P from GT-1 part B (forge), added before GT-2; L, W and M new
here; F from forge's plan review (2026-11-07). The memory contract is
[contracts/memory.md](./contracts/memory.md). RP-2 (T022, 2026-12-01: beacon, forge and mithril SIGN WITH CHANGES)
changed §1.1, §1.4, §1.5, §2.1, §2.2, §3, §4, §6 and §9; re-sign pending (plan, Gates).*

Notation:
- `wₖ` is limb k, a signed JVM `Long` read as an unsigned 64-bit digit.
- `u(x)` is that unsigned reading.
- `cmpU` is `java.lang.Long.compareUnsigned`.
- `mulHi` is `Math.unsignedMultiplyHigh`.

---

## 1. `UInt256` (`domain/UInt256.scala`)

### 1.1 Layout

```text
final class UInt256 private[domain] (
  private[ethereum] val w0: Long,   // bits   0..63   (least significant)
  private[ethereum] val w1: Long,   // bits  64..127
  private[ethereum] val w2: Long,   // bits 128..191
  private[ethereum] val w3: Long    // bits 192..255  (bit 255 = the EVM sign bit)
) extends Ordered[UInt256]
```

- value = u(w0) + u(w1)·2⁶⁴ + u(w2)·2¹²⁸ + u(w3)·2¹⁹².
- **Every 4-tuple is a valid value.** There is no constructor check: today's `require(n >= 0 && n < 2^256)` goes,
  because the representation cannot hold anything else.
- The object is immutable. It has no `lazy val` (R-16), no cached `bytes` and no cached `BigInt` (R-6, R-14).
- Size: 48 bytes, one object (R-1).
- **No `given Ordering`, and `derives CanEqual` only if it is free** (mithril C1, RP-2). `Ordered[UInt256]` supplies
  the unsigned ordering through `Ordering.ordered`. An alias `given` in the companion compiles to a lazy val, which
  R-16 forbids. `derives CanEqual` is inert (no `strictEquality`) and is kept only if `javap` on `UInt256$.class`
  shows no `$lzy` member and no LambdaMetafactory site (R-7, T036).

### 1.2 Constants (shared instances)

| Name | Limbs (w0, w1, w2, w3) | Note |
|---|---|---|
| `Zero` | (0, 0, 0, 0) | `apply(false)` returns it |
| `One` | (1, 0, 0, 0) | `apply(true)` returns it |
| `Two` | (2, 0, 0, 0) | no `src/main` caller (part A row 3); kept |
| `MaxValue` | (−1, −1, −1, −1) | 2²⁵⁶ − 1 |
| `Size` | — | `32` |

### 1.3 Comparison, sign and equality

- **Unsigned compare** (`compare`, `<`, `>`, `<=`, `>=`, `min`, `max`, `Ordering`):
  ```text
  c = cmpU(a.w3, b.w3); if c != 0 return c
  c = cmpU(a.w2, b.w2); if c != 0 return c
  c = cmpU(a.w1, b.w1); if c != 0 return c
  return cmpU(a.w0, b.w0)
  ```
  A signed compare on any limb breaks it: E32, E35 (a 2²⁵⁵ endowment against a 2²⁵⁵−1 balance), P12, L05.
- **Sign**: `isNegative` ⇔ `w3 < 0` (bit 255).
- **Signed compare** (`slt`, `sgt`): `java.lang.Long.compare(a.w3, b.w3)` first, then `cmpU` on w2, w1 and w0. In
  two's complement the order is the signed order of the top limb, then the unsigned order of the rest (E33, L06).
- **`isZero`** ⇔ `(w0 | w1 | w2 | w3) == 0`.
- **`equals`**: for a `UInt256`, all four limbs equal. For anything else, `other == toBigInt`, the cooperative branch
  kept per S6 (R-6). It is asymmetric, exactly as today.
- **`hashCode`**: equal to `toBigInt.hashCode`, computed from the limbs without allocating (formula in R-6, VERIFY at
  S1, pinned by P11).
- **`min` and `max` on a tie** return `that`, as today (C12).

### 1.4 Limb rules, member by member

"Rows" are the named GT-2 cases that pin each rule (§9). Shift and index operands are full words; "≥ 256" means any
of w1..w3 non-zero, or `cmpU(w0, 256) >= 0`. The member and the opcode (SHL, SHR, SAR) use **one shared inline
predicate** for this check, so the two cannot drift apart (beacon, RP-2).

| Member | Limb rule | Rows |
|---|---|---|
| `+` | add with carry, low to high; the carry out of w3 is dropped | E01, L03 |
| `-` | subtract with borrow; the borrow out is dropped | E02, L04 |
| `*` | truncated 4 × 4 schoolbook: for i + j ≤ 3 accumulate lo(a_i·b_j) into r_{i+j}; for i + j ≤ 2 also mulHi(a_i, b_j) into r_{i+j+1}; carries out of r₃ are dropped. That is 10 low products and 6 `mulHi` *(wording corrected at RP-2, forge change 5)* | E03, L03 |
| `unary_-` | `~x + 1` | E34, O14 |
| `unary_~` | `~` per limb | E34 |
| `&`, `\|`, `^` | per limb | — |
| `div`, `mod` | divisor zero → `Zero`; else Algorithm D (§2.2): `div` stores q, `mod` is remainder-only | E04, E05, E11, L07–L09, L12 |
| `sdiv` | divisor zero → `Zero`; unsigned divide of the absolute values; negate q iff the signs differ (truncation toward zero) | E07–E09, E10a, E10b |
| `smod` | divisor zero → `Zero`; unsigned remainder of the absolute values; negate r iff the dividend is negative | E12, E13 |
| `addmod(b, N)` | §3.2 | E14–E16, L11 |
| `mulmod(b, N)` | §3.1 | E17, E18 |
| `**` | R-2: right-to-left square-and-multiply with truncated `*`, over the bits of e up to its bit length; e = 0 → `One` | E19–E21 |
| `<<` (s) | s ≥ 256 → `Zero`; else q = s/64, r = s%64, `out_k = (in_{k−q} << r) \| (if r == 0 then 0 else in_{k−q−1} >>> (64−r))` with in_{<0} = 0. **The `r == 0` branch is required: the JVM masks `>>> 64` to `>>> 0`** | E26, L01, L10 |
| `>>` (s) | mirror of `<<` | E27, L01, L10 |
| `sshift` (s) | s ≥ 256 → `MaxValue` if negative else `Zero`; else negative x → `~((~x) >> s)`, non-negative x → `x >> s` | E28, L01, L10 |
| `signExtend(b)` | b ≥ 31 → `this` (index 31 is the identity by construction); else p = 8b+7, k = p/64; if bit p is set, set every bit above p, else clear them | E23, E24 |
| `getByte(i)` | i ≥ 32 → `Zero`; else `(w_{3 − i/8} >>> (56 − 8·(i%8))) & 0xff` (index 0 = the MSB) | E25 |
| `numberOfLeadingZeros` (new, S2) | first non-zero limb from w3 down: 64·(3−k) + `Long.numberOfLeadingZeros(w_k)`; zero → 256 | E31, L02 |
| `byteSize` | zero → 0; else `(256 − numberOfLeadingZeros + 7) / 8` | E22, C10, L02 |
| `fillingAdd` | add with carry; a carry out → `MaxValue` | C11 |
| `slt`, `sgt`, `isZero`, `compare` | §1.3 | E32, E33, P12 |
| `isValidInt` (new, S2) | `w1 == 0 && w2 == 0 && w3 == 0 && (w0 >>> 31) == 0` | O04, O05 |
| `isNegative` (new, S2) | `w3 < 0L` (bit 255; RP-3, beacon). SAR's sign read; `toSign` is retired with it (T054) | E28 |
| `toInt` | `w0.toInt & Int.MaxValue` (low 31 bits) | C01, P10 |
| `toLong` | `w0 & Long.MaxValue` (low 63 bits) | C02, P10 |
| `toByte` (new, S1) | `w0.toByte` | C03 |

### 1.5 Conversions in and out

| Member | Rule | Rows |
|---|---|---|
| `apply(Long)` and the `Int`/`Byte`/`Long` implicits | `(n, s, s, s)` with `s = n >> 63`: sign extension | C06, P01, P02 |
| `apply(Boolean)`, `bool2UInt256` | `One` or `Zero` | — |
| `apply(BigInt)`, `toUInt256` | limb k = `n.bigInteger.shiftRight(64k).longValue()`, i.e. n mod 2²⁵⁶ | C05, P03 |
| `apply(ByteString)`, `apply(Array[Byte])` | length > 32 → `IllegalArgumentException` (D3), thrown by an explicit, non-inline `tooLong(n)` in the companion with today's exact message, `"requirement failed: Input byte array cannot be longer than " + Size + ": " + n` (RP-2, B-541 a); else a big-endian fold, right-aligned; empty → `Zero` | C04, P04 |
| `toBigInt`, `uint256ToBigInt` | 32-byte big-endian magnitude → `new BigInteger(1, mag)` → `BigInt`; never negative | P05 |
| `bytes` | 32 bytes, big-endian, from w3 down to w0, built per call into an `Array[Byte](32)` wrapped with `ByteString.fromArrayUnsafe` (the array is never retained; mithril C8) | C07, P06, P17 |
| `toHexString` | `"0x"` + lowercase hex padded to an even length (0 → `"0x00"`) | C08, P08 |
| `toHexQuantity` (new, S2) | `"0x"` + minimal lowercase hex (0 → `"0x0"`); every limb below the most significant non-zero one is exactly 16 digits (RP-3, beacon) | C08 (T044's member rows), S0 trace goldens, `wide-limbs` (RP-3) |
| `toString` = `toSignedDecString`, `toDecString` | signed or unsigned decimal through `toBigInt` | C09, P09 |

*(Added at RP-2, forge change 6f.)* `apply(BigInt)`, `toUInt256` and `apply(ByteString)` mask or accept leading zeros.
They are not validators. No slice may move a wire, RLP or JSON value onto them, or replace a width or canonicality
check with them. RP-3 and RP-4 list every new or moved such call site with its upstream bound.

---

## 2. Kernels (`domain/UInt256Kernels.scala`, `private[ethereum] object UInt256Kernels`)

### 2.1 Inline kernels (the cheap operations)

Shape: `inline def add[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(inline k: (Long, Long, Long, Long) => R): R`.
Unary and ternary shapes follow the same pattern, and predicates return `Boolean` or `Int` directly.

| Instantiation | Continuation |
|---|---|
| `UInt256` members | `(r0, r1, r2, r3) => new UInt256(r0, r1, r2, r3)` |
| The word stack (S3) | `(r0, r1, r2, r3) => { words(d) = r0; words(d+1) = r1; words(d+2) = r2; words(d+3) = r3 }` |

Covered: add, sub, mul (truncated), neg, not, and, or, xor, shl/shr/sar (s < 256, after the shared ≥ 256 predicate,
§1.4), signExtend (b < 31), byte (i < 32), lt, gt, slt, sgt, eq, isZero, numberOfLeadingZeros, fillingAdd.

**Kernel-shape rules** *(mithril C5, RP-2)*. Kernels do not pass lambdas to other kernels. A continuation may not
assign to a captured `var`, and kernels use no `boundary`, by-name argument or `for`. T033 records each member's
`javap -c` bytecode length in §B (a note about the 325-bytecode inline threshold, not a gate).

### 2.2 Array kernels (the heavy operations)

Shape: `def udivrem(src: Array[Long], uOff: Int, uLen: Int, vOff: Int, q: Array[Long], qOff: Int, r: Array[Long], rOff: Int, scratch: Array[Long]): Unit`
and the members built on it: `div`, `mod`, `sdiv`, `smod`, `addmod`, `mulmod`, `exp`.

Algorithm D state (R-3), all in `scratch`, an `Array[Long](UInt256Kernels.ScratchLimbs)` with `ScratchLimbs = 26`, at
fixed offsets: `un` [0, 9), `vn` [9, 13), `qt` [13, 18), `prod` [18, 26). *(Rewritten at RP-2, 2026-12-01: forge
change 1 and mithril C13. The table before it gave `qt` 5 limbs and said nothing of MULMOD's quotient width.)*

| Region | Offset | Limbs | Content |
|---|---|---|---|
| `un` | 0 | 9 | dividend shifted left by s, plus one top limb (8 for MULMOD's product, + 1) |
| `vn` | 9 | 4 | divisor shifted left by s |
| `qt` | 13 | 5 | quotient limbs, written only by `div` and `sdiv` (a 4-limb dividend gives at most 4). `mod`, `smod` and the reductions inside `addmod` and `mulmod` run remainder-only: each q̂ is used in D4–D6 and never stored, because an 8-limb dividend over a 1- to 3-limb modulus has 6 to 8 quotient digits |
| `prod` | 18 | 8 | MULMOD's 512-bit product (§3.1); also ADDMOD's a′ [18, 22) and b′ [22, 26) (§3.2) |
| `ckpt` | — | — | not here: the stack's checkpoint is separate (§5.4) |

- The regions are the union of what the operations need; the per-operation maxima are lower (mulmod 8 + 9 + 4, div
  5 + 4 + 4, mod 5 + 4).
- **Remainder-only.** Quotient digits are stored only by `div` and `sdiv`. E17 (MaxValue · MaxValue mod 12) is the
  8-by-1 case that would overrun a stored quotient.
- Short division by a 1-limb divisor uses the 2-by-1 chain with no scratch. The divisor is normalised by s, and the
  dividend limbs are shifted as they are read, with the s = 0 guard (L09).
- `**` keeps its base and accumulator in `un` [0, 8) or in locals. ADDMOD's reductions are remainder-only like MULMOD's.
- **The size is fixed.** If T034 needs more scratch, it stops: a larger layout is a data-model change that needs
  beacon, forge and mithril to re-sign, and T029's budget is recomputed as 48 + 16 + 8 × limbs, never loosened by hand.
  Today's budget: 48 + 224 (16 + 8 × 26) = 272 ≤ 288.
- T029 references `ScratchLimbs`, never the literal 26, and asserts (i) exact-size runs over the worst-case shapes,
  (ii) a garbage-prefilled scratch gives the same results as a fresh one, and (iii) the 272 ≤ 288 arithmetic.
- *beacon proposed `qt` = 8 limbs (a 26-limb layout with no `prod` and a 5-limb `aux`). The main session took forge's
  and mithril's remainder-only layout instead (RP-2 conflict 1); beacon accepted it at RP-2's re-sign, 2026-12-01.*

The steps are D1 normalise, D2–D7 per quotient limb (estimate by 2-by-1 `divlu`, correct at most twice, multiply and
subtract, add back on borrow), and D8 unnormalise the remainder. The fast paths are listed in R-3.

### 2.3 Where each form is used

| Caller | Cheap ops | Heavy ops |
|---|---|---|
| `UInt256` members (domain, ledger, jsonrpc, tests; the interpreter before S3) | inline kernels → one new `UInt256` | copy the limbs into a fresh scratch, run the array kernel, build one `UInt256` |
| The word stack (S3) | inline kernels writing into the destination slot | the array kernel on the stack's own array and its own scratch: no allocation |

## 3. The 512-bit intermediates

### 3.1 MULMOD (a·b mod N)

```text
if N.isZero                 → Zero                                   (E18)
prod[0..7] = a × b          (schoolbook 4×4: r_{i+j} += lo(a_i·b_j); r_{i+j+1} += mulHi(a_i, b_j); carries)
if prod[4..7] == 0          → prod[0..3] mod N                        (Algorithm D, 4 by n, remainder-only)
else                        → prod[0..7] mod N                        (Algorithm D, 8 by n, remainder-only)
```

Both reductions are remainder-only (§2.2): an 8-by-n reduction has up to 9 − n quotient digits, and none is stored.

No limb of the product is dropped before the reduction. That is the property E17 discriminates
(MaxValue·MaxValue mod 12 = 9; wrap-first gives 1).

### 3.2 ADDMOD ((a + b) mod N)

```text
if N.isZero                 → Zero                                   (E16)
a' = if a >= N then a mod N else a
b' = if b >= N then b mod N else b
(s, carry) = a' + b'        (256-bit add, carry out kept)
if carry or s >= N          → s − N  (mod 2^256)                      exact: a' + b' < 2N
else                        → s
```

E14 gives 1 and E15 gives 2, so a wrap-first implementation, which gives 0 and 1, fails both. L11 forces the carry
branch: addmod(2²⁵⁶−2, 2²⁵⁶−2, 2²⁵⁶−1) = 2²⁵⁶−3 and addmod(2²⁵⁵, 2²⁵⁵, 2²⁵⁵+1) = 2²⁵⁵−1. The reductions of a and b
are remainder-only (§2.2). a′ is written to `prod` [18, 22) and b′ to `prod` [22, 26), which ADDMOD otherwise
leaves unused; an operand already below N is copied there unchanged. The sum, its carry and the final subtraction
are in locals. The word stack uses the same offsets in its own scratch. *(RP-2 re-sign, forge and beacon, 2026-12-01.)*

## 4. The oracle (test tree only)

`src/test/scala/com/chipprbots/ethereum/domain/oracle/BigIntUInt256.scala` is today's class verbatim, renamed. It is
never on a main classpath. Its partial members are handled by name in GT-2 (R-12):
- `/` by zero throws (no case: D1);
- `<<`, `>>` and `sshift` above 255: compared against the oracle wrapped with the EIP-145 guard ("s ≥ 256 → `Zero`,
  or the sign fill for `sshift`; else oracle(s)"), on full-word shift generators. E29 and E30 are no longer exclusions
  *(RP-2, beacon and forge)*;
- `apply` of more than 32 bytes: "both throw".

S4 adds a second oracle, `src/test/scala/com/chipprbots/ethereum/vm/oracle/ImmutableMemory.scala`: today's
`vm/Memory.scala` verbatim, renamed. It is total on the operations the generator uses, so it has no exclusions.

## 5. The word stack (`vm/Stack.scala`, slice S3)

### 5.1 Layout

```text
final class Stack private (
  private var words: Array[Long],   // 4 × capacity; slot s = words(4s .. 4s+3), limb 0 first
  private var top: Int,             // live words = size; slots [0, top) are live, slot 0 = bottom
  val maxSize: Int                  // 1024 (YP 9.1), or smaller in tests
)

depth i (0 = top)  ↔  slot (top − 1 − i)  ↔  longs [4(top−1−i), 4(top−1−i)+3]

capacity: 16 words at construction → doubles on a push that needs it → never above maxSize
full stack: 4 × 1024 longs = 32 KiB  (DC-7's bound; R-10 explains growth over preallocation)
```

### 5.2 Invariants

- 0 ≤ `top` ≤ `maxSize` ≤ 1024, and capacity ≥ `top`.
- Longs at or beyond `4·top` are garbage and **never observable**: `equals`, `hashCode`, `toSeq`, `snapshot`,
  `toString` and every reader touch only live slots.
- No two slots share storage. DUP copies four limbs, and a `UInt256` pushed or popped is copied in or out.

### 5.3 State transitions (in `exec` only)

| Operation | Effect | Writes |
|---|---|---|
| `push(word)`, `pushInt`, `pushBytes`, `pushZero` | grow if `top == capacity`; slot `top` ← value; `top += 1` (ignored when `top == maxSize`, as today) | 4 longs |
| `drop(n)` | `top −= n` (n ≤ top) | none |
| unary in place | reads slot `top−1`, writes slot `top−1` | 4 longs |
| binary in place | reads slots `top−1` (a) and `top−2` (b), writes slot `top−2`, `top −= 1` | 4 longs |
| ternary in place | reads `top−1`, `top−2`, `top−3`, writes `top−3`, `top −= 2` | 4 longs |
| `dup(i)` | copies slot `top−1−i` to slot `top`, `top += 1` | 4 longs |
| `swap(i)`, `exchange(i, j)` | exchanges two slots' limbs | 8 longs |

### 5.4 The checkpoint (EIP-8037 shortfall only)

`checkpoint(n)` copies the top `n` words (n = the opcode's `delta`, at most 7) and `top` into a lazily allocated
buffer of 7 × 4 longs. `rollback()` restores them. `OpCode.execute` takes the checkpoint only when `stateGas > 0`, and
rolls back only on the path that returns `state.copy(gas = 0).withError(OutOfGas)` after `exec` (R-10 (c), row W07).
It is never taken before Amsterdam or on ETC, as row F07 proves.

### 5.5 Per-frame cost

One `Stack` object and a 64-long array (512 bytes) per frame. The heavy-kernel scratch (`ScratchLimbs` = 26 longs,
§2.2) and the checkpoint buffer (28 longs) are allocated lazily, on the first use in that frame.

## 6. Views: what opcodes, gas functions and tracers get

| Consumer | Gets | Lifetime | May mutate? | Checked by |
|---|---|---|---|---|
| `calcGas`, `baseGas`, `varGas`, `stateGasDelta`, `recordReadsBeforeOutOfGas`, `availableInContext`, `address()`, `addressAndKey`, CALL's helpers, CREATE2's salt read | `state.stack`'s read-only accessors (`peek`, `isZeroAt`, `int31At`, `isValidIntAt`, `byteSizeAt`, `addressAt`) | the call | **no** | W04 (contract test over every opcode of every table) |
| `exec` / `execAndSpendGas` | the live stack: readers, then mutators, after every check that returns the pre-instruction stack | the step | yes | W05, the S0 trace goldens |
| `OpCode.execute` (EIP-8037) | `checkpoint` / `rollback` | the step | yes | W07 |
| Tracers' `prevState.stack` | a **snapshot**, a separate `Stack` with the pre-step words, taken by `VM.exec` once, before `execute`, only when a tracer is set, and shared by both hooks | as long as the tracer wants | no (it is a copy) | W06, the S0 trace goldens |
| Tracers' `state.stack` in `onStepStart` (StructLogTracer's `stack` column; CallTracer's CREATE and CREATE2 operands) | the live pre-step stack | **only during `onStepStart`** | no | contract §5; the no-mutator check landing with T070 |
| Tracers' `nextState.stack` | the live stack. What a tracer keeps from it is a `toSeq` copy (VmTracer's `exPush`, StructLogTracer's `FrameSnap`) | **only during `onStep`**; kept only as an owned copy | no | contract §5; the five tracers (rp4-stack-tables.md §3.1); the no-mutator check landing with T070 |
| `VM.exec`'s `log.trace` | the live stack, formatted synchronously | the call | no | — |
| Tracers' `state.memory` in `onStepStart` (S4; StructLogTracer's memory capture, CallTracer's CREATE2 read) | the live buffer, which is the pre-step memory. No snapshot is taken (RP-5 B9). CallTracer's read is a non-expanding, guarded `view` (B2) | **only during `onStepStart`**; rendered or `copyOut` before returning | no | M11, the S0 trace goldens with memory capture on |
| Tracers' `prevState.memory` (S4) | the **same live buffer** as `nextState.memory` (`before` replaces only the stack): post-step. **Not to be read** | — | no | the `scripts/spec021/` check that forbids `prevState.memory` and `before.memory` in `vm/*Tracer.scala` (T093) |
| Tracers' `nextState.memory` (S4) | the live buffer, read through `copyOut` during `onStep` (VmTracer, after MSTORE and MSTORE8) | only during `onStep` | no | the S0 vmTrace goldens |
| Memory escapes (S4): initcode, RETURN, REVERT, LOG data, precompile output | owned copies (`copyOut`; the VM wrapper for precompile output). Reason (A) aliasing, except RETURN and REVERT: (R) retention (B12) | unbounded (receipts, code, RETURNDATA) | — | M06, M15, GT-3 |
| CALL-family input (S4) | a read-only `view` of the caller's buffer; an owned copy only where retained: `InternalTransaction.data` under `traceInternalTransactions`, taken before the output write-back (B4); CallTracer's kept `input`, copied by CallTracer (B5) | the duration of `vm.call` | no | M15, GT-3 |
| `ProgramResult` | no stack | — | — | — |
| Tests | `Stack.of(words*)` (bottom first, like today's `push(Seq)`), `snapshot()`, `toSeq` | — | — | the 15 migrated vm test files |

*(RP-2 note, 2026-12-01, for RP-4 and RP-5.)* B-609 (b864d46f1c) added tracer reads that this table does not list yet:
StructLogTracer reads `nextState.stack` on every step into a per-frame `FrameSnap` (a copy), and the callTracer reads
CREATE2 initcode from memory in `onStepStart`, before the opcode is charged. RP-4 re-audits the stack reads (R-10 (d)'s
line references are stale) and RP-5 the memory read; each adds its row here. *(RP-4, 2026-12-02: the stack rows are
added above. Five tracers read the stack. The `toSeq` and `peek` results are owned `UInt256`s, which is what makes
StructLogTracer's and VmTracer's retained copies, and PrestateTracer's set of words, safe. rp4-stack-tables.md §3.)* *(RP-5,
2026-12-03: the memory rows are above. Three tracers read memory, none of them `prevState.memory`:
rp5-memory-tables.md §3.)*

## 7. `ProgramState` (`vm/ProgramState.scala`)

- The field `stack: Stack = Stack.empty()` keeps its type. **Its meaning changes in S3**: it is the frame's live
  stack, and every `copy` of the state shares it. The doc comment on the field says so.
- `withStack(s)` stays, for installing a snapshot (the VM's tracer path, word-stack contract §5) and for tests.
- `stepWithStack` and `jumpWithStack` lose their stack parameter, because a mutated stack needs no re-attaching. The
  old forms are removed with their last caller; there is no back-compat overload.
- `ProgramState.equals` (case-class equality) compares the stack's content at call time. Only tests use it.
- **S4** applies the same rule to `memory: Memory = Memory.empty`: it is the frame's live buffer, shared by every
  `copy`. `withMemory` stays, for tests; its 16 uses in `OpCode.scala` go.
- **Spec 039 S1** makes `pc` and `gas` live as well, with one difference: a `copy` does not share them, it snapshots
  them. An instruction that only changes the stack advances both on the state it runs on and returns that state
  (`advanceInPlace`, `jumpInPlace`, which replace `stepAndSpendGas` and `jumpAndSpendGas`); `step`, `goto` and
  `spendGas` still return a copy. The rules are in `specs/039-evm-frame-hot-path/contracts/live-pc-gas.md`.

## 8. `Memory`: the per-frame mutable buffer (`vm/Memory.scala`, slice S4; research R-11)

S3 leaves `Memory` as it is today. S4 changes its representation and its interface together.

### 8.1 Layout

```text
final class Memory private (
  private var buf: Array[Byte],   // materialised bytes + spare capacity; null until the first write
  private var written: Int,       // materialised length (today's underlying.length)
  private var _size: Int          // EVM memory size in bytes, the highest end touched, NOT rounded to 32 (as today)
)

[0, written)        stored bytes (may contain zeros)
[written, buf.len)  spare capacity: always zero (invariant)
[written, size)     logical zero tail: never allocated; reads produce zero-page views
```

| Field | Range | Note |
|---|---|---|
| `size` | 0 ≤ size ≤ 2³¹ − 1 | `calcMemCost` makes anything larger out of gas before `exec` (T01–T05). MSIZE = 32 · ⌈size/32⌉, as today |
| `written` | 0 ≤ written ≤ size | grows only on a write, never on a read, `expand` or SHA3 |
| `buf.length` | written < buf.length ≤ `Int.MaxValue − 8` | growth: `max(end + 1, len + len/2, 1024)` on a write whose end reaches `buf.length` (R-11.3 (b); RP-5 B7) |

### 8.2 Invariants

- Every byte of `buf` at or past `written` is zero.
- **`buf.length > written`** whenever `buf` exists (RP-5 B7). No view of `buf` is then full-length, so Pekko's
  `toArrayUnsafe`, `compact`, `asInputStream` and `++` of adjacent views never hand out `buf` itself.
- `size`, `written` and the buffer belong to one frame. They are shared only by that frame's `ProgramState` copies,
  and never pooled or reused.
- Two kinds of `ByteString` share `buf`: CALL-family input, as a read-only `view` valid for the duration of `vm.call`,
  while this frame is suspended and nothing writes its buffer; and in-step views that keep nothing (CallTracer's
  CREATE2 address).
  - Every other `ByteString` that leaves an operation is a `copyOut` copy.
  - So is any CALL input that is retained past the call.
  - The process-wide zero page is only ever read.
- `equals` and `hashCode` are on content (size, and the stored bytes without trailing zeros), independent of
  `written` and of capacity, as today.

### 8.3 Operations

| Operation | Today (`UInt256` offsets, returns a new `Memory`) | After S4 (`Int` offsets after the gas check; mutates in place) |
|---|---|---|
| MLOAD | `load(offset): (UInt256, Memory)` | `loadWordInto(offset, stack)`: 32 bytes into a new top slot's limbs; `size` = max(size, offset + 32) |
| MSTORE | `store(offset, uint)` | `storeWordFrom(offset, stack, depth)`: limbs to bytes |
| MSTORE8 | `store(offset, b: Byte)` | `storeByte(offset, b)` |
| a store of bytes | `store(offset, data: ByteString)` | `write(offset, src: ByteString)`; empty `src` → no-op (T01) |
| a copy with zero padding | `store(offset, sliceBytes(...))` | `writePadded(offset, size, src, srcFrom, srcLen)`: the overlap, then **zeros written** over the rest (M14) |
| MCOPY | `load(src, n)` then `store(dst, data)` | `move(dst, src, n)`: memmove through `System.arraycopy`, with zero fill for any source at or past `written` (M05) |
| CALL-family input | `load(offset, size)` (a shared slice) | `view(offset, size): ByteString`: a **read-only view** of `buf` plus zero-page views, with no copy, valid for the duration of `vm.call`. An owned copy is taken only where it is retained (internal-tx tracing, `onCallEnter`). It does not change `size` (R-11.3 (c)) |
| a read that escapes and is paid per byte (initcode, RETURN, REVERT, LOG) | `load(offset, size): (ByteString, Memory)` | `copyOut(offset, size): ByteString`, an owned copy plus zero-page views. **It does not change `size`**; the opcode calls `expand` when it commits (R-11.3 (d)) |
| precompile output | the precompile's `ByteString` (identity: the input itself) | copied in the VM's precompile-call wrapper before it leaves `vm.call` (R-11.3 (c)) |
| SHA3 | `loadZeroPadded` | `hashRegion(offset, size)`: the overlap copied into the digest, the tail streamed as zeros; then `expand` |
| CALL out region | `expand(offset, size)` | `expand(end: Int)`: `size = max(size, end)`; a caller with a size-zero region does not call it (T05) |
| CALL output write-back | `store(outOffset, returnData.take(k))` | `write(outOffset, returnData.take(k))` with k = min(outSize, len): **no padding**, the rest of the out region untouched (RP-5 B8; go-ethereum `Memory.Set`) |
| CALL's forwarded gas | `calcStartGas` on the immutable pre-step `state.memory.size` | the **pre-expansion** `size`: `calcStartGas` runs before any `expand` or write in the step, or reads a `size` captured at the start of `exec` (RP-5 B1) |
| tracer pre-step view | StructLogTracer in `onStepStart` (live, pre-step) | unchanged: the live buffer in `onStepStart`, no snapshot (R-11.3 (h), RP-5 B9). `snapshot(): Memory` (a copy of `[0, written)` with the same `size`) exists for tests |
| `size`, `equals`, `hashCode`, `toString` | — | unchanged semantics |

### 8.4 Per-frame cost

- One `Memory` object per frame, and no buffer until the first write.
- After that, amortised O(1) per written byte, with at most 50% slack.
- Escaped regions cost O(region) each, not O(memory).

## 9. Named cases (the GT-2 and opcode-suite tables)

| IDs | Source | Level | Lands in |
|---|---|---|---|
| E01–E35 (E10 split into E10a and E10b at RP-2), C01–C12 | GT-1 part A §5 | type (GT-2) | S1 |
| O01–O15 | GT-1 part A §5, with FR-010's invariants | opcode | S0 |
| F01–F07 | forge's plan review (C10, C12, C13, C15, C16, C17) | opcode, opcode table, ETC configs | S0 |
| F08, F09 | forge's RP-2 review (change 2) | opcode, ETH Osaka and the ETC matrix | S0 level: green on today's tree; they land in S1's tests-first commit, because S0 has merged. F08 re-runs at S3 |
| P01–P16 | GT-1 part B (forge), added before GT-2; numbered here | type, codec, domain | S0 (codec rows), S1 (type rows) |
| P17–P23, P25 | GT-1 part B §11 (P17–P23), beacon's RP-2 review (P25); entered at RP-2 | codec, domain, opcode | P17, P23 and P25 at S0 level (in S1's tests-first commit, as F08); P18–P22 at S1 |
| L01–L09 | this plan (limb boundaries) | type (GT-2) | S1 |
| L10–L12 | the RP-2 reviews: L10 beacon, L11 and L12 forge | type (GT-2); L10 also opcode | S1 |
| W01–W10 | this plan (word stack) | stack, opcode, tracer | S3 |
| M01–M15 | this plan (mutable memory, FR-012); M15 and the ETC eras of M10/M13 from forge's re-check; amended at RP-5 (B1, B4–B8, B11; forge-1 to forge-5) | memory, opcode, tracer, ETC configs | S4 (tests first) |

**P rows** (from GT-1 part B, numbered here):

| ID | Case | Expected |
|---|---|---|
| P01 | `apply(Long)`: −1L, `Long.MinValue` | MaxValue; 2²⁵⁶ − 2⁶³ |
| P02 | `int2UInt256(−1)`; `byte2UInt256((-1).toByte)`; `byte2UInt256(0x80.toByte)` | MaxValue; MaxValue; 2²⁵⁶ − 128 |
| P03 | `apply(BigInt)` for {−2²⁵⁶−1, −2²⁵⁶, −2²⁵⁵, −1, 2²⁵⁶, 2²⁵⁶+1, 2⁵¹²−1, k·2²⁵⁶ ± δ} | the low 256 bits (two's complement) |
| P04 | `apply(ByteString)` of length 0..32 with leading zeros; length 33 | the value; `IllegalArgumentException` |
| P05 | `toBigInt` at 2⁶³, 2⁶⁴−1, 2¹²⁷, 2¹²⁸−1, 2¹⁹¹, 2²⁵⁵, 2²⁵⁶−1 | non-negative and exact |
| P06 | `bytes` | exactly 32 bytes, big-endian, including all-zero inner limbs and a top byte of 0x80 |
| P07 | RLP of {0, 0x7f, 0x80, 0x0100, 2²⁵⁶−1} | `0x80`; `0x7f`; `0x81 80`; `0x82 01 00`; `0xa0` ff×32 |
| P08 | `toHexString` | 0 → `"0x00"`; 0xf → `"0x0f"`; MaxValue → `"0x"` + 64 `f` |
| P09 | `toString` / `toSignedDecString` of 2²⁵⁵ and MaxValue; `toDecString` | −2²⁵⁵ and `"-1"`; unsigned |
| P10 | `toInt` of 2³¹, 2³²+5, MaxValue; `toLong` of 2⁶³, MaxValue | 0, 5, `Int.MaxValue`; 0, `Long.MaxValue` |
| P11 | `equals` with `0`, `0L`, `BigInt(0)`; `hashCode` over GT-2 words | cooperative true; `hashCode == BigInt.hashCode` |
| P12 | unsigned `compare` | 2²⁵⁵ > 2²⁵⁵ − 1 |
| P13 | `Timestamp(−1L).toUInt256` | 2⁶⁴ − 1 |
| P14 | `Address(UInt256)` | the last 20 bytes |
| P15 | the memory-cost out-of-gas sentinel (formerly `MaxValue / 2`) | exactly the `BigInt` 2²⁵⁵ − 1 (pinned at `calcMemCost`); since B-609 a halting step's structLog `gasCost` is 0, so the value is visible only as the out-of-gas decision (C9, F01, O07) *(RP-2, beacon and forge)* |
| P16 | `WorldStateProxy.getBalance` round trip | identity |
| P17 | SNAP slim-account integers: `bigIntToUnsignedByteArray(u)` through the implicit, for u ∈ {0, 1, 0x7f, 0x80, 0xff, 0x100, 2⁶⁴−1, 2⁶⁴, 2²⁵⁵, 2²⁵⁶−1} (SnapServer.scala:171–173). S0 level | equal to `u.bytes.dropWhile(_ == 0)`, the RLP string payload before its length prefix; zero → empty |
| P18 | storage-trie key bytes, as a property over GT-2 words: `byteArrayBigIntSerializer.toBytes(u.toBigInt)` (dom/package.scala:19–21) | `== u.bytes` |
| P19 | storage value bytes for u ≠ 0: `rlp.encode[BigInt](u.toBigInt)` (dom/package.scala:23–26) | `== rlp.encode(u.toRLPEncodable)` |
| P20 | subtraction by masking: `Account(balance = b).increaseBalance(UInt256(−x)).balance` for b = 2²⁵⁶−1 and x ∈ {0, 1, 2²⁵⁵, b}; also balance = x for each x, and balance 2⁶⁴ with x = 1 (the borrow crosses limbs through the masked add) | b − x; 0; 2⁶⁴ − 1 |
| P21 | `Account` decode of nonce and balance strings of length 0, 1 (0x00), 31, 32 and 33 (0x01 lead) (Account.scala:49–50) | the value mod 2²⁵⁶; **never throws**. *This pins today's lenient decode. geth's RLP decoder rejects a uint256 with a leading zero or more than 32 bytes; whether SNAP and state decoding should too is a herald/vault item outside 021 (spec, Routed outside 021)* |
| P22 | `Address(BigInt)` of 2¹⁶⁰ + a and −1; `Address(−1L)` | a; 0xff×20; 0xff×20 |
| P23 | header words on ETC configs, in `EtcOpCodeEdgeRowsSpec`: NUMBER, GASLIMIT, DIFFICULTY and CHAINID (61, 63) at Mordor and mainnet magnitudes; BASEFEE at the Olympia test block. S0 level | exact |
| P24 | reserved for the H1 fix (part B §11) | not a 021 row |
| P25 | the ETH sibling of P23, in `OpCodeEdgeRowsSpec` (beacon, RP-2): CHAINID at 1, 11155111, 560048 and 7091047534; SLOTNUM with the field absent and at 2⁶³ and 2⁶⁴−1; BASEFEE and BLOBBASEFEE at large values. S0 level | exact; SLOTNUM does not sign-extend |

**E rows amended at RP-2** (part A's E10 had its fourth pair transposed; erratum in part A §5):

| ID | Case | Expected |
|---|---|---|
| E10a | (−2²⁵⁵) sdiv (2²⁵⁵−1) | −1 (truncation toward zero) |
| E10b | (2²⁵⁵−1) sdiv (−2²⁵⁵) | 0 |

E10's other three pairs keep the ID E10: (−2²⁵⁵) sdiv 1 = −2²⁵⁵, (−2²⁵⁵) sdiv (−2²⁵⁵) = 1, 1 sdiv (−2²⁵⁵) = 0.

**S0 codec goldens** (forge S2; the bytes are written as literals in the test, captured from the pre-swap tree and
cross-checked against an independent source where one exists):
- Account RLP at nonce and balance ∈ {0x7f, 0x80, 0xff, 0x100, 2²⁵⁵, 2²⁵⁶−1};
- the CREATE address at nonce ∈ {1, 0x7f, 0x80, 0x100, 2⁶⁴−2};
- `toHexString` and `toString` strings;
- the `InvalidJump` error string;
- access-list storage-key bytes → tx hash;
- storage-trie key hash for slots {0, 1, 2²⁵⁵, 2²⁵⁶−1};
- JSON quantities for {0, 0xf, 2²⁵⁵, 2²⁵⁶−1};
- structLog stack hex; the Prestate nonce as a decimal.

**F rows** (forge's plan review, 2026-11-07; all S0, all green on today's tree, and unchanged through S1 to S4):

| ID | Case | Expected / asserts |
|---|---|---|
| F01 | `calcMemCost` with memSize 0 (unless stated) and (offset, size) ∈ (2²⁵⁶−1, 1), (2²⁵⁶−1, 0), (2⁶⁴, 2⁶⁴), (2³¹, 2²⁵⁶ − 2³¹) (the `UInt256` sum wraps to exactly 0), (0, 2³¹−1), (1, 2³¹−1), and one case with `memNeeded <= memSize` | the exact `BigInt` result: the sentinel 2²⁵⁵−1 where `memNeeded > 2³¹−1`, 0 for size 0 and for `memNeeded <= memSize`, else `c(memNeeded) − c(memSize)` (C9, C10) |
| F02 | `wordsForBytes` at 0, 1, 32, 33, 2⁶³−1, 2⁶³, 2⁶⁴−1, 2⁶⁴ and 2²⁵⁶−1 | exact and unbounded; 2⁶³−1 / 2⁶³ pin S2's `Long` threshold n < 2⁶³ (C10, C11) |
| F03 | SSTORE on the **ETC** chain config, by block number: below Phoenix (the Frontier rule), at Phoenix (EIP-2200), at Magneto (EIP-2929 cold and warm); keys and values in {0, 1, 2²⁵⁵, 2²⁵⁶−1} | gas, refund and the storage root as today (C12) |
| F04 | pre-EIP-150 CALL gas on an ETC Homestead config (a block between 1,150,000 and 2,500,000), for CALL, CALLCODE and DELEGATECALL: requests of 2⁶⁴+5 and MaxValue with about 10⁵ gas available | OutOfGas in `calcGas` with the stack unchanged; the charged cost is the full request plus memory plus extra (`gasCap` returns the raw request when `subGasCapDivisor` is `None`) (C13) |
| F05 | the Olympia opcodes on the ETC table, at the Olympia (test) block: MCOPY (O06's vectors), CLZ at 0, 1, 2⁶⁴ and MaxValue, BASEFEE, TLOAD and TSTORE with keys 2²⁵⁵ and MaxValue | results and gas as today (C15) |
| F06 | **opcode-table golden**: for each ETC fork (`forBlock` at each boundary block, Olympia at a test block) and each ETH fork, the list of (byte, name, delta, alpha, constant gas) | byte-identical from S0 through S4: forge S5 has a test (C17) |
| F07 | "before Amsterdam every instruction's state-gas delta is zero" (`OpCodeContractSpec`), extended to the ETC (config, block) matrix of C14 | zero everywhere on ETC, so the EIP-8037 checkpoint is provably never taken on ETC (C16) |
| F08 | *(forge, RP-2.)* The SHL, SHR and SAR **opcodes** on ETH Osaka and on every `EtcForkMatrix` era from Agharta on: the shift set {256, 257, 2³¹, 2³²−1, 2³², 2⁶³, 2⁶⁴, 2⁶⁴+1, 2¹²⁸+1, 2¹⁹²+1, 2²⁵⁵, 2²⁵⁵+1, MaxValue} × values {0, 1, 2²⁵⁵−1, 2²⁵⁵, x0, MaxValue}; plus a generated property over `wordGen` × `wordGen` (≥ 10⁴ fast, ≥ 10⁷ full) | the model "s ≥ 256 → 0, or the sign fill for SAR; else the oracle member". It implements D2's "opcode wrappers on every shift"; green on today's tree, re-run at S3 |
| F09 | *(forge, RP-2.)* EXP's charged gas over `EtcForkMatrix.eras`, for exponents {0, 1, 255, 256, 2⁶⁴−1, 2⁶⁴, 2¹²⁸, 2¹⁹², MaxValue} | G_exp + G_expbyte·byteSize, at 10 per byte in the Frontier and Homestead eras and 50 from PostEip150 on |

**L rows** (limb boundaries, new):

| ID | Case | Pins |
|---|---|---|
| L01 | SHL, SHR, SAR members and opcodes by 63, 64, 65, 127, 128, 129, 191, 192, 193 on limb-pattern words | the `>>> 64` trap |
| L02 | `numberOfLeadingZeros` and `byteSize` at 2^(64k) − 1, 2^(64k), 2^(64k) + 1 for k = 1, 2, 3 | limb hand-off |
| L03 | carry chains: (2⁶⁴−1) + 1, (2¹²⁸−1) + 1, (2¹⁹²−1) + 1, MaxValue + 1; `*` with carries into every limb | carry propagation |
| L04 | borrow chains: 2⁶⁴ − 1, 2¹²⁸ − 1, 2¹⁹² − 1, 0 − 1 | borrow propagation |
| L05 | `compare`: (`Long.MinValue`, 0, 0, 0) vs (`Long.MaxValue`, 0, 0, 0), and the same at w1, w2 and w3 | a signed-limb compare |
| L06 | `slt`/`sgt` with equal w3 and lower limbs whose top bit differs | a signed compare below w3 |
| L07 | Algorithm D add-back (D6): dividend [0, 0, 2⁶³, 2⁶³−1], divisor [1, 0, 2⁶³] (little-endian), and neighbours | D6 reached (scoverage) |
| L08 | Algorithm D double correction (D3 test true twice) | D3 |
| L09 | divisors with a top bit already set (normalisation shift 0), with one to four limbs | the `>>> 64` trap in D1 |
| L10 | *(beacon, RP-2.)* SHL, SHR and SAR at **member and opcode level**, over the shift set {256, 257, 2³¹, 2³²−1, 2³², 2⁶³, 2⁶⁴, 2⁶⁴+1, 2¹²⁸+1, 2¹⁹²+1, 2²⁵⁵, 2²⁵⁵+1, MaxValue}, on non-negative and negative values | `Zero`, or `MaxValue` for SAR of a negative value (EIP-145); a guard that tests only w0 fails at 2⁶⁴+1 |
| L11 | *(forge, RP-2.)* ADDMOD's carry branch (§3.2): addmod(2²⁵⁶−2, 2²⁵⁶−2, 2²⁵⁶−1); addmod(2²⁵⁵, 2²⁵⁵, 2²⁵⁵+1) | 2²⁵⁶−3; 2²⁵⁵−1 |
| L12 | *(forge, RP-2.)* a D3 case whose r̂ overflows 2⁶⁴ after the first correction, constructed and checked with the same base-2⁶⁴ `divmnu` model as L07 and L08 | D3's stop at r̂ ≥ 2⁶⁴ (scoverage proof at T039) |

**W rows** (word stack, S3):

| ID | Case |
|---|---|
| W01 | PUSH1..PUSH32 truncated by the end of the code: the missing low-order bytes read as zero, as today (`Program.immediate`). go-ethereum right-pads the push data |
| W02 | DUP then mutate the copy: the source is unchanged |
| W03 | DUP16, SWAP16, DUPN, SWAPN and EXCHANGE at the depths EIP-8024 allows |
| W04 | `calcGas`, `stateGasDelta`, `recordReadsBeforeOutOfGas` and `availableInContext` leave the stack bit-identical, for every opcode of every table, on full-range words (GT-2's anchors), over the ETH builders **and the ETC (config, block) matrix** (C14) |
| W05 | each of the 24 error states returns the stack it returns today (rp4-stack-tables.md §2): the 22 `withError` sites, `VM.scala:329`'s undefined opcode and REVERT's state, over the same matrix. CREATE2's initcode limit leaves the salt under the `Zero` (ETH Shanghai+, ETC Spiral+). VmTracer's `exPush` is asserted on every alpha > 0 row |
| W06 | tracers' `prevState.stack` is the pre-step stack for SLOAD, SSTORE, BALANCE, EXTCODE*, SELFDESTRUCT, MSTORE, MSTORE8, CALL, CALLCODE, DELEGATECALL and STATICCALL, with AccessListTracer run beside the four golden tracers, over the same matrix (RP-4 §4 row 2) |
| W07 | EIP-8037 shortfall after `exec`: `nextState.stack` is the pre-instruction stack, for SSTORE and SELFDESTRUCT (the only two that reach it) |
| W08 | `equals`, `hashCode` and `toString` against StackSpec's `Vector` model over random operation sequences |
| W09 | growth across 16, 32, …, 1024 words; overflow at `maxSize` |
| W10 | lenient behaviour as today: pop of an empty stack yields `Zero`; push onto a full stack is ignored |

**M rows** (mutable memory, S4; each passes on today's immutable `Memory` before the swap):

| ID | Case | Pins |
|---|---|---|
| M01 | a store of empty data at any offset, including the 2³¹−1 limit: `size` and the bytes unchanged | T01 |
| M02 | a read or `copyOut` of size 0 at any offset: no expansion | T03, O02 |
| M03 | a read past `written`: zero-filled; `size` grows to the end when the opcode commits; `written` and capacity unchanged | lazy zero tail |
| M04 | `expand(end)` with end ≤ size, and CALL's size-zero out region: no-op | T05 |
| M05 | MCOPY forward overlap (dst > src), backward overlap (dst < src), dst = src, a source past `written`, a source straddling `written`, a source past capacity, size 0 with offsets 2²⁵⁶−1 | EIP-5656, O02, O06 |
| M06 | escape isolation: LOG data, RETURN and REVERT data and CREATE initcode are unchanged after the same region is written again. This includes LOG data on the ETC Frontier and PostEip150 eras, comparing the receipt's RLP bytes and the receipts root (forge-2; the bloom does not take the data) | receipts, code |
| M07 | a 1,000,000-byte never-written CALL input through a deep recursion: no materialisation per level (`static_Call1MB1024Calldepth` under the bench's 512 MB heap) | `Memory.scala:24-30` |
| M08 | SHA3 over about 1.5 GB of never-written memory: the hash is correct and nothing is materialised (`randomStatetest94`) | `Memory.scala:48-52` |
| M09 | growth across 1 KiB × 1.5ᵏ; writes that straddle `written`; writes at the capacity end | growth policy |
| M10 | every memory-touching failure and early-out path leaves the `size` and bytes it leaves today (RP-5 §2). The halting rows (CREATE's initcode limit, preflight OOG and EIP-8037 shortfall; RETURNDATACOPY's overflow; an opcode out of gas before `exec`) are asserted at the opcode level; the caller-visible rows (a CALL that fails with no revert: in and out expanded, output not written; a CALL that reverts: output written; a CALL that succeeds; CREATE's `InvalidCall`, revert, halt and success on ETH Frontier, Homestead, Shanghai and Amsterdam, B6) through the caller's MSIZE and its next expansion. B1's row: a CALL whose in region expands memory forwards today's gas, seen by the child's GAS, with in and out disjoint, nested and equal (ETH Frontier, Tangerine Whistle, Berlin, Osaka; ETC per forge-1). **Also over the pre-Atlantis ETC eras** (below 1,150,000; 1,150,000–2,500,000; 2,500,000–8,772,000; forge R1-b), with these cases:<ul><li>CALL `InvalidCall` from depth 1024 and from insufficient balance;</li><li>a child's exceptional halt with no REVERT;</li><li>a Frontier CREATE whose code deposit cannot be paid (success, empty code, memory expanded), and the same case from Homestead (failure, memory expanded);</li><li>F04's pre-EIP-150 CALL requests out of gas in `calcGas` (memory unchanged);</li><li>B1's forwarded-gas pin on the PostEip150, Atlantis, Magneto and Olympia eras, requesting at least the 63/64 cap over an in region whose expansion costs at least 64 gas; Frontier and Homestead as non-regression rows, where the child receives exactly the request (forge-1).</li></ul>Every ETC row is an `EtcForkMatrix` era's (config, header) pair (forge-5) | FR-012 |
| M11 | the tracers' pre-step view: structLog with memory capture shows the pre-step memory for MSTORE, MSTORE8, MCOPY, CALLDATACOPY, RETURNDATACOPY and CALL | DC-8, FR-012 |
| M12 | `equals`, `hashCode` and `toString` equal the oracle's for the same content, whatever `written` and capacity are | `Memory.scala:135-147` |
| M13 | MSIZE after an expansion by MLOAD (it expands within its own step), by `expand`, by a store, and after a failed CALL; also over M10's pre-Atlantis ETC eras | G27 |
| M14 | CALLDATACOPY, CODECOPY, EXTCODECOPY and RETURNDATACOPY whose source runs past its end, over previously written memory: the padding writes zeros. Its sibling (RP-5 B8, ETH Frontier on and ETC Frontier on): a CALL returning 10 bytes into a 32-byte out region over written memory leaves bytes 10–31 unchanged, and `size` covers the whole out region | T06, T08 |
| M15 | CALL input as a view (forge R1-a):<ul><li>(a) CALL the identity precompile with input region R, MSTORE over R, then RETURNDATACOPY returns the **original** bytes (the precompile output is owned); StructLogTracer's `returnData` likewise. Before Atlantis (ETC Homestead and PostEip150, forge-3): an identity CALL with `outOffset = inOffset + 1`, and one whose out region ends past the buffer's capacity; the caller's MLOAD of the out region equals today's;</li><li>(b) with `traceInternalTransactions` on, and under callTracer, the recorded input is unchanged after the caller rewrites R, including an in/out overlap written back by the call (B4, B5);</li><li>(c) a bench case: a loop of warm value-free CALLs to an EOA, with written inputs of 1 KiB and of 1 MiB. Allocated bytes per CALL must not depend on the input size, within noise (§B row 16). A dependence fails S4. Recorded beside it, not gated: a CREATE loop on an ETH Frontier-rules config (B11) and on the ETC Mystique and Spiral eras (forge-4).</li></ul> | the CALL-input DoS; RETURNDATA aliasing |

## 10. Measurements

`research.md` §B holds one row per measurement and one column per slice tip. The method of each row is in quickstart
§5.
