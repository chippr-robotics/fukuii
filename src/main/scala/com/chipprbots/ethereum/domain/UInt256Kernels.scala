package com.chipprbots.ethereum.domain

/** Spec 021 (data-model §2, research R-1 to R-5): the limb kernels behind [[UInt256]], written once for both forms of a
  * word, the four-`Long` value and (from S3) the word stack's `Array[Long]` slot.
  *
  * A word is four limbs, little-endian: value = u(w0) + u(w1)·2^64 + u(w2)·2^128 + u(w3)·2^192, each limb a signed JVM
  * `Long` read as an unsigned 64-bit digit. Bit 255 (the top bit of w3) is the EVM sign bit.
  *
  * '''Inline kernels''' (§2.1) take limbs and hand the four result limbs to an `inline` continuation `k`, which Scala 3
  * beta-reduces at the call site: `UInt256` passes `new UInt256(_, _, _, _)`, the word stack four array stores. No
  * closure survives compilation (R-1, checked by `scripts/spec021/check_no_closures.sh`). Kernel-shape rules (mithril
  * C5): a kernel never passes a lambda to another kernel, a continuation never assigns a captured `var`, and no kernel
  * uses `boundary`, a by-name argument or `for`.
  *
  * '''Array kernels''' (§2.2, §3) are ordinary methods over one fixed scratch of [[ScratchLimbs]] limbs: Knuth's
  * Algorithm D and the 512-bit MULMOD, ADDMOD and EXP built on it and on the inline kernels.
  *
  * Every comparison of limbs is unsigned (`java.lang.Long.compareUnsigned`) unless it is the sign limb's.
  */
// scalastyle:off magic.number
// scalastyle:off number.of.methods
// scalastyle:off method.length
private[ethereum] object UInt256Kernels:

  // ── Limb helpers ────────────────────────────────────────────────────────────────────────────────────────────────

  /** The carry out of a limb addition `s = a + b + c` (c ∈ {0, 1}), from its operands and its 64-bit sum: 0 or 1. */
  inline def carryOut(a: Long, b: Long, s: Long): Long = ((a & b) | ((a | b) & ~s)) >>> 63

  /** The borrow out of a limb subtraction `d = a - b - c` (c ∈ {0, 1}), from its operands and its difference: 0 or 1. */
  inline def borrowOut(a: Long, b: Long, d: Long): Long = ((~a & b) | ((~a | b) & d)) >>> 63

  /** 1 if `a < b` unsigned, else 0. */
  inline def ltU(a: Long, b: Long): Long = if java.lang.Long.compareUnsigned(a, b) < 0 then 1L else 0L

  /** The bits a left shift by `r` (0 ≤ r < 64) carries out of the top of `x`. `r == 0` carries nothing: the JVM masks
    * `x >>> 64` to `x >>> 0`, so the branch is required (L01, L09).
    */
  inline def spillLeft(x: Long, r: Int): Long = if r == 0 then 0L else x >>> (64 - r)

  /** The bits a right shift by `r` (0 ≤ r < 64) carries out of the bottom of `x`; `r == 0` carries nothing. */
  inline def spillRight(x: Long, r: Int): Long = if r == 0 then 0L else x << (64 - r)

  /** Whether the word (s0, s1, s2, s3) is ≥ `bound`, for a non-negative `bound` below 2^63: any upper limb set, or w0
    * unsigned ≥ `bound`. A guard that tests only w0 fails at 2^64 + 1 (L10).
    */
  inline def isAtLeast(s0: Long, s1: Long, s2: Long, s3: Long, bound: Long): Boolean =
    (s1 | s2 | s3) != 0L || java.lang.Long.compareUnsigned(s0, bound) >= 0

  /** EIP-145's guard, shared by the shift members (`<<`, `>>`, `sshift`) and the shift opcodes (SHL, SHR, SAR) so the
    * two cannot drift apart (data-model §1.4, beacon RP-2): a shift of 256 or more moves every bit out.
    */
  inline def isWideShift(s0: Long, s1: Long, s2: Long, s3: Long): Boolean = isAtLeast(s0, s1, s2, s3, 256L)

  // ── Inline kernels: arithmetic (§2.1) ───────────────────────────────────────────────────────────────────────────

  /** a + b mod 2^256: add with carry, low to high; the carry out of w3 is dropped (E01, L03). */
  inline def add[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(
      inline k: (Long, Long, Long, Long) => R
  ): R =
    val r0 = a0 + b0
    val c0 = carryOut(a0, b0, r0)
    val r1 = a1 + b1 + c0
    val c1 = carryOut(a1, b1, r1)
    val r2 = a2 + b2 + c1
    val c2 = carryOut(a2, b2, r2)
    k(r0, r1, r2, a3 + b3 + c2)

  /** a − b mod 2^256: subtract with borrow; the borrow out of w3 is dropped (E02, L04). */
  inline def sub[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(
      inline k: (Long, Long, Long, Long) => R
  ): R =
    val r0 = a0 - b0
    val c0 = borrowOut(a0, b0, r0)
    val r1 = a1 - b1 - c0
    val c1 = borrowOut(a1, b1, r1)
    val r2 = a2 - b2 - c1
    val c2 = borrowOut(a2, b2, r2)
    k(r0, r1, r2, a3 - b3 - c2)

  /** a · b mod 2^256: the truncated 4 × 4 schoolbook, 10 low products and 6 `unsignedMultiplyHigh` (E03, L03). Each
    * step adds at most two limbs to a 128-bit product, so no high half overflows.
    */
  inline def mul[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(
      inline k: (Long, Long, Long, Long) => R
  ): R =
    // Row b0: (p1, p2, p3) accumulate a1·b0, a2·b0 and a3·b0 over the high half of a0·b0.
    val h00 = Math.unsignedMultiplyHigh(a0, b0)
    val l10 = a1 * b0
    val p1 = l10 + h00
    val c1 = Math.unsignedMultiplyHigh(a1, b0) + ltU(p1, l10)
    val l20 = a2 * b0
    val p2 = l20 + c1
    val c2 = Math.unsignedMultiplyHigh(a2, b0) + ltU(p2, l20)
    val p3 = a3 * b0 + c2
    // Row b1.
    val l01 = a0 * b1
    val r1 = l01 + p1
    val d1 = Math.unsignedMultiplyHigh(a0, b1) + ltU(r1, l01)
    val l11 = a1 * b1
    val x2 = l11 + d1
    val e2 = Math.unsignedMultiplyHigh(a1, b1) + ltU(x2, l11)
    val q2 = x2 + p2
    val f2 = e2 + ltU(q2, x2)
    val q3 = p3 + a2 * b1 + f2
    // Row b2.
    val l02 = a0 * b2
    val r2 = l02 + q2
    val g3 = Math.unsignedMultiplyHigh(a0, b2) + ltU(r2, l02)
    // Row b3: only its low product reaches limb 3.
    k(a0 * b0, r1, r2, q3 + a1 * b2 + g3 + a0 * b3)

  /** −a mod 2^256 = ~a + 1 (E34, O14). The +1 carries into a limb exactly when every limb below it is zero. */
  inline def neg[R](a0: Long, a1: Long, a2: Long, a3: Long)(inline k: (Long, Long, Long, Long) => R): R =
    val c0 = if a0 == 0L then 1L else 0L
    val c1 = if a1 == 0L then c0 else 0L
    val c2 = if a2 == 0L then c1 else 0L
    k(-a0, ~a1 + c0, ~a2 + c1, ~a3 + c2)

  /** ~a, per limb (E34). */
  inline def not[R](a0: Long, a1: Long, a2: Long, a3: Long)(inline k: (Long, Long, Long, Long) => R): R =
    k(~a0, ~a1, ~a2, ~a3)

  /** a & b, per limb. */
  inline def and[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(
      inline k: (Long, Long, Long, Long) => R
  ): R = k(a0 & b0, a1 & b1, a2 & b2, a3 & b3)

  /** a | b, per limb. */
  inline def or[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(
      inline k: (Long, Long, Long, Long) => R
  ): R = k(a0 | b0, a1 | b1, a2 | b2, a3 | b3)

  /** a ^ b, per limb. */
  inline def xor[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(
      inline k: (Long, Long, Long, Long) => R
  ): R = k(a0 ^ b0, a1 ^ b1, a2 ^ b2, a3 ^ b3)

  /** a + b, saturating at 2^256 − 1: a carry out of w3 gives `MaxValue` (C11). */
  inline def fillingAdd[R](a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long)(
      inline k: (Long, Long, Long, Long) => R
  ): R =
    val r0 = a0 + b0
    val c0 = carryOut(a0, b0, r0)
    val r1 = a1 + b1 + c0
    val c1 = carryOut(a1, b1, r1)
    val r2 = a2 + b2 + c1
    val c2 = carryOut(a2, b2, r2)
    val r3 = a3 + b3 + c2
    if carryOut(a3, b3, r3) != 0L then k(-1L, -1L, -1L, -1L) else k(r0, r1, r2, r3)

  // ── Inline kernels: shifts, SIGNEXTEND, BYTE (§1.4) ─────────────────────────────────────────────────────────────

  /** a << s for 0 ≤ s < 256 (the caller applies [[isWideShift]] first): q = s / 64 whole limbs, then r = s % 64 bits
    * (E26, L01).
    */
  inline def shl[R](a0: Long, a1: Long, a2: Long, a3: Long, s: Int)(inline k: (Long, Long, Long, Long) => R): R =
    val q = s >>> 6
    val r = s & 63
    val x0 = if q == 0 then a0 else 0L
    val x1 = if q == 0 then a1 else if q == 1 then a0 else 0L
    val x2 = if q == 0 then a2 else if q == 1 then a1 else if q == 2 then a0 else 0L
    val x3 = if q == 0 then a3 else if q == 1 then a2 else if q == 2 then a1 else a0
    k(x0 << r, (x1 << r) | spillLeft(x0, r), (x2 << r) | spillLeft(x1, r), (x3 << r) | spillLeft(x2, r))

  /** a >>> s (logical) for 0 ≤ s < 256, the mirror of [[shl]] (E27, L01). */
  inline def shr[R](a0: Long, a1: Long, a2: Long, a3: Long, s: Int)(inline k: (Long, Long, Long, Long) => R): R =
    val q = s >>> 6
    val r = s & 63
    val x0 = if q == 0 then a0 else if q == 1 then a1 else if q == 2 then a2 else a3
    val x1 = if q == 0 then a1 else if q == 1 then a2 else if q == 2 then a3 else 0L
    val x2 = if q == 0 then a2 else if q == 1 then a3 else 0L
    val x3 = if q == 0 then a3 else 0L
    k((x0 >>> r) | spillRight(x1, r), (x1 >>> r) | spillRight(x2, r), (x2 >>> r) | spillRight(x3, r), x3 >>> r)

  /** a >> s (arithmetic, EVM SAR) for 0 ≤ s < 256: a negative a is `~((~a) >>> s)`, so the logical shift runs on
    * `a ^ fill` and the result is xored back with `fill`, the sign limb (E28, L01).
    */
  inline def sar[R](a0: Long, a1: Long, a2: Long, a3: Long, s: Int)(inline k: (Long, Long, Long, Long) => R): R =
    val fill = a3 >> 63
    val n0 = a0 ^ fill
    val n1 = a1 ^ fill
    val n2 = a2 ^ fill
    val n3 = a3 ^ fill
    val q = s >>> 6
    val r = s & 63
    val x0 = if q == 0 then n0 else if q == 1 then n1 else if q == 2 then n2 else n3
    val x1 = if q == 0 then n1 else if q == 1 then n2 else if q == 2 then n3 else 0L
    val x2 = if q == 0 then n2 else if q == 1 then n3 else 0L
    val x3 = if q == 0 then n3 else 0L
    k(
      ((x0 >>> r) | spillRight(x1, r)) ^ fill,
      ((x1 >>> r) | spillRight(x2, r)) ^ fill,
      ((x2 >>> r) | spillRight(x3, r)) ^ fill,
      (x3 >>> r) ^ fill
    )

  /** SIGNEXTEND for 0 ≤ b < 31 (the caller returns the word unchanged for b ≥ 31): p = 8b + 7 is the sign bit, in limb
    * p / 64; if it is set every bit above it is set, else cleared (E23, E24).
    */
  inline def signExtend[R](a0: Long, a1: Long, a2: Long, a3: Long, b: Int)(inline k: (Long, Long, Long, Long) => R): R =
    val p = 8 * b + 7
    val limb = p >>> 6
    val bit = p & 63
    val x = if limb == 0 then a0 else if limb == 1 then a1 else if limb == 2 then a2 else a3
    val fill = -((x >>> bit) & 1L) // −1 if the sign bit is set, else 0
    val mask = -1L >>> (63 - bit) // bits 0..bit
    val ext = (x & mask) | (fill & ~mask)
    k(
      if limb == 0 then ext else a0,
      if limb == 1 then ext else if limb < 1 then fill else a1,
      if limb == 2 then ext else if limb < 2 then fill else a2,
      if limb == 3 then ext else fill
    )

  /** BYTE for 0 ≤ i < 32 (the caller gives `Zero` for i ≥ 32): byte i counted from the most significant (E25). */
  inline def byte[R](a0: Long, a1: Long, a2: Long, a3: Long, i: Int)(inline k: (Long, Long, Long, Long) => R): R =
    val limb = 3 - (i >>> 3)
    val x = if limb == 0 then a0 else if limb == 1 then a1 else if limb == 2 then a2 else a3
    k((x >>> (56 - 8 * (i & 7))) & 0xffL, 0L, 0L, 0L)

  // ── Inline kernels: predicates (§1.3) ───────────────────────────────────────────────────────────────────────────

  /** Unsigned three-way compare, −1, 0 or 1: w3 first, every limb unsigned (E32, P12, L05). */
  inline def compareU(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Int =
    val c =
      if a3 != b3 then java.lang.Long.compareUnsigned(a3, b3)
      else if a2 != b2 then java.lang.Long.compareUnsigned(a2, b2)
      else if a1 != b1 then java.lang.Long.compareUnsigned(a1, b1)
      else java.lang.Long.compareUnsigned(a0, b0)
    if c < 0 then -1 else if c > 0 then 1 else 0

  /** Signed (two's-complement) three-way compare, −1, 0 or 1: the sign limb w3 signed, the rest unsigned (E33, L06). */
  inline def compareS(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Int =
    val c =
      if a3 != b3 then java.lang.Long.compare(a3, b3)
      else if a2 != b2 then java.lang.Long.compareUnsigned(a2, b2)
      else if a1 != b1 then java.lang.Long.compareUnsigned(a1, b1)
      else java.lang.Long.compareUnsigned(a0, b0)
    if c < 0 then -1 else if c > 0 then 1 else 0

  inline def lt(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Boolean =
    compareU(a0, a1, a2, a3, b0, b1, b2, b3) < 0

  inline def gt(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Boolean =
    compareU(a0, a1, a2, a3, b0, b1, b2, b3) > 0

  inline def slt(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Boolean =
    compareS(a0, a1, a2, a3, b0, b1, b2, b3) < 0

  inline def sgt(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Boolean =
    compareS(a0, a1, a2, a3, b0, b1, b2, b3) > 0

  inline def eq(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Boolean =
    a0 == b0 && a1 == b1 && a2 == b2 && a3 == b3

  inline def isZero(a0: Long, a1: Long, a2: Long, a3: Long): Boolean = (a0 | a1 | a2 | a3) == 0L

  /** 256 minus the bit length, 0..256: the first non-zero limb from w3 down; zero gives 256 (E31, L02). */
  inline def numberOfLeadingZeros(a0: Long, a1: Long, a2: Long, a3: Long): Int =
    if a3 != 0L then java.lang.Long.numberOfLeadingZeros(a3)
    else if a2 != 0L then 64 + java.lang.Long.numberOfLeadingZeros(a2)
    else if a1 != 0L then 128 + java.lang.Long.numberOfLeadingZeros(a1)
    else 192 + java.lang.Long.numberOfLeadingZeros(a0)
