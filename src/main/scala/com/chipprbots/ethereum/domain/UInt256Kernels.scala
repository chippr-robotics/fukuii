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
  * C5): an inline kernel never passes a lambda to another kernel, a continuation never assigns a captured `var`, and no
  * kernel uses `boundary`, a by-name argument or `for`.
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

  /** The borrow out of a limb subtraction `d = a - b - c` (c ∈ {0, 1}), from its operands and its difference: 0 or 1.
    */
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

  /** a >> s (arithmetic, EVM SAR) for 0 ≤ s < 256: a negative a is `~((~a) >>> s)`, so the logical shift runs on `a ^
    * fill` and the result is xored back with `fill`, the sign limb (E28, L01).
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

  inline def eqLimbs(a0: Long, a1: Long, a2: Long, a3: Long, b0: Long, b1: Long, b2: Long, b3: Long): Boolean =
    a0 == b0 && a1 == b1 && a2 == b2 && a3 == b3

  inline def isZero(a0: Long, a1: Long, a2: Long, a3: Long): Boolean = (a0 | a1 | a2 | a3) == 0L

  /** 256 minus the bit length, 0..256: the first non-zero limb from w3 down; zero gives 256 (E31, L02). */
  inline def numberOfLeadingZeros(a0: Long, a1: Long, a2: Long, a3: Long): Int =
    if a3 != 0L then java.lang.Long.numberOfLeadingZeros(a3)
    else if a2 != 0L then 64 + java.lang.Long.numberOfLeadingZeros(a2)
    else if a1 != 0L then 128 + java.lang.Long.numberOfLeadingZeros(a1)
    else 192 + java.lang.Long.numberOfLeadingZeros(a0)

  // ── Array kernels: the scratch layout (§2.2) ────────────────────────────────────────────────────────────────────

  /** The fixed scratch of the heavy kernels, in limbs: `un` [0, 9), `vn` [9, 13), `qt` [13, 18), `prod` [18, 26). A
    * larger layout is a data-model change that needs RP-2's three reviewers to re-sign (data-model §2.2).
    */
  final val ScratchLimbs = 26

  /** `un`: the normalised dividend plus one top limb (9: MULMOD's 8-limb product + 1); the remainder after D8. */
  final val Un = 0

  /** `vn`: the divisor (4 limbs), normalised in place by the long division. */
  final val Vn = 9

  /** `qt`: the quotient (5 limbs), written only by `div` and `sdiv` (`storeQ`). */
  final val Qt = 13

  /** `prod`: MULMOD's 512-bit product (8 limbs); ADDMOD's reduced a′ at [18, 22) and b′ at [22, 26) (§3.2). */
  final val Prod = 18

  /** ADDMOD's b′, the upper half of `prod`. */
  final val Prod2 = 22

  /** EXP's accumulator, in `un` [4, 8); its base is in `un` [0, 4) (R-2). */
  final val ExpAcc = 4

  /** The significant limbs of s[off, off + len): one past the highest non-zero limb, or 0. */
  def significantLimbs(s: Array[Long], off: Int, len: Int): Int =
    var n = len
    while n > 0 && s(off + n - 1) == 0L do n -= 1
    n

  /** Unsigned compare of the n-limb numbers at s[a, a + n) and s[b, b + n): −1, 0 or 1. */
  def compareLimbs(s: Array[Long], a: Int, b: Int, n: Int): Int =
    var i = n - 1
    var c = 0
    while c == 0 && i >= 0 do
      c = java.lang.Long.compareUnsigned(s(a + i), s(b + i))
      i -= 1
    if c < 0 then -1 else if c > 0 then 1 else 0

  /** The 2-by-1 step: ⌊(u1·2^64 + u0) / v⌋ for a normalised v (top bit set) and u1 < v unsigned, so the quotient fits
    * 64 bits. Hacker's Delight `divlu`: two 64/32 half-steps, each estimate corrected while it is too large and r̂ is
    * below 2^32 (R-3, forge change 3: every comparison unsigned). The remainder is `u0 - q * v` (mod 2^64), exact
    * because it is below v.
    */
  def divlu(u1: Long, u0: Long, v: Long): Long =
    val b = 1L << 32
    val vn1 = v >>> 32
    val vn0 = v & 0xffffffffL
    val un1 = u0 >>> 32
    val un0 = u0 & 0xffffffffL
    var q1 = java.lang.Long.divideUnsigned(u1, vn1)
    var rhat = u1 - q1 * vn1
    var again = true
    while again do
      if java.lang.Long.compareUnsigned(q1, b) >= 0 ||
        java.lang.Long.compareUnsigned(q1 * vn0, (rhat << 32) | un1) > 0
      then
        q1 -= 1
        rhat += vn1
        again = java.lang.Long.compareUnsigned(rhat, b) < 0
      else again = false
    // The partial remainder (u1·2^32 + un1) − q1·v is below v, so 64-bit wrapping arithmetic is exact.
    val un21 = (u1 << 32) + un1 - q1 * v
    var q0 = java.lang.Long.divideUnsigned(un21, vn1)
    rhat = un21 - q0 * vn1
    again = true
    while again do
      if java.lang.Long.compareUnsigned(q0, b) >= 0 ||
        java.lang.Long.compareUnsigned(q0 * vn0, (rhat << 32) | un0) > 0
      then
        q0 -= 1
        rhat += vn1
        again = java.lang.Long.compareUnsigned(rhat, b) < 0
      else again = false
    (q1 << 32) | q0

  /** Knuth's Algorithm D (TAOCP vol. 2 §4.3.1; R-3) on 64-bit limbs, in the scratch `s` (§2.2).
    *
    * In: the dividend at s[src, src + len), len ≤ 8 (`src` is [[Un]] or [[Prod]]); the divisor at s[Vn, Vn + 4), not
    * zero. Out: the remainder at s[Un, Un + 4); when `storeQ` (len ≤ 4: `div` and `sdiv` only) the quotient at s[Qt, Qt
    * + 4). Every other reduction is remainder-only: each q̂ is used in D4–D6 and never stored, since an 8-limb dividend
    * over a 1- to 3-limb divisor has 6 to 8 quotient digits (E17). `vn` and the rest of `un` are clobbered. Nothing is
    * read before it is written, so the scratch may hold garbage on entry.
    *
    * Paths: a dividend below the divisor (quotient 0, remainder the dividend); a 1-limb divisor, the 2-by-1 chain with
    * the dividend shifted as it is read; otherwise D1 normalise, D2–D7 per quotient limb, D8 unnormalise.
    */
  def udivrem(s: Array[Long], src: Int, len: Int, storeQ: Boolean): Unit =
    val n = significantLimbs(s, Vn, 4)
    val m = significantLimbs(s, src, len)
    if storeQ then
      s(Qt) = 0L
      s(Qt + 1) = 0L
      s(Qt + 2) = 0L
      s(Qt + 3) = 0L
      s(Qt + 4) = 0L
    if m < n || (m == n && compareLimbs(s, src, Vn, n) < 0) then
      // The dividend is below the divisor: quotient 0, remainder the dividend (m < n ≤ 4, or m == n ≤ 4).
      var i = 0
      while i < 4 do
        s(Un + i) = if i < m then s(src + i) else 0L
        i += 1
    else if n == 1 then shortDivision(s, src, m, storeQ)
    else longDivision(s, src, m, n, storeQ)

  /** Division by a 1-limb divisor: the normalised divisor v′ = v << sh, and the dividend's limbs shifted left by sh as
    * they are read (the sh = 0 guard, L09), each step a 2-by-1 [[divlu]] whose high half is the running remainder.
    */
  private def shortDivision(s: Array[Long], src: Int, m: Int, storeQ: Boolean): Unit =
    val sh = java.lang.Long.numberOfLeadingZeros(s(Vn))
    val v = s(Vn) << sh
    var r = spillLeft(s(src + m - 1), sh) // the normalised dividend's top limb, below 2^sh ≤ v
    var i = m - 1
    while i >= 0 do
      val d = (s(src + i) << sh) | (if i == 0 then 0L else spillLeft(s(src + i - 1), sh))
      val q = divlu(r, d, v)
      r = d - q * v
      if storeQ then s(Qt + i) = q
      i -= 1
    s(Un) = r >>> sh
    s(Un + 1) = 0L
    s(Un + 2) = 0L
    s(Un + 3) = 0L

  /** Algorithm D proper, for an m-limb dividend over an n-limb divisor, 2 ≤ n ≤ m. */
  private def longDivision(s: Array[Long], src: Int, m: Int, n: Int, storeQ: Boolean): Unit =
    // D1: normalise. sh brings the divisor's top bit to bit 63; the dividend gains a top limb, un[m].
    val sh = java.lang.Long.numberOfLeadingZeros(s(Vn + n - 1))
    var i = n - 1
    while i > 0 do
      s(Vn + i) = (s(Vn + i) << sh) | spillLeft(s(Vn + i - 1), sh)
      i -= 1
    s(Vn) = s(Vn) << sh
    // Top down, so that src == Un is safe: un[i] reads src[i] and src[i - 1], neither yet overwritten.
    s(Un + m) = spillLeft(s(src + m - 1), sh)
    i = m - 1
    while i > 0 do
      s(Un + i) = (s(src + i) << sh) | spillLeft(s(src + i - 1), sh)
      i -= 1
    s(Un) = s(src) << sh

    val vTop = s(Vn + n - 1)
    val vNext = s(Vn + n - 2)
    var j = m - n
    while j >= 0 do
      // D3: estimate q̂ from the top two limbs of the window; un[j + n] ≤ vTop holds throughout.
      val ujn = s(Un + j + n)
      val ujn1 = s(Un + j + n - 1)
      val ujn2 = s(Un + j + n - 2)
      var qhat = 0L
      var rhat = 0L
      var rhatOverflow = false
      if ujn == vTop then
        // ⌊(ujn·2^64 + ujn1) / vTop⌋ ≥ 2^64: start from 2^64 − 1, with r̂ = ujn1 + vTop, which may reach 2^64.
        qhat = -1L
        rhat = ujn1 + vTop
        rhatOverflow = java.lang.Long.compareUnsigned(rhat, ujn1) < 0
      else
        qhat = divlu(ujn, ujn1, vTop)
        rhat = ujn1 - qhat * vTop
      // Correct while q̂·v[n−2] > r̂·2^64 + u[j+n−2] (a 128-bit compare), stopping once r̂ ≥ 2^64 (L08, L12).
      var correcting = !rhatOverflow
      while correcting do
        val ph = Math.unsignedMultiplyHigh(qhat, vNext)
        val pl = qhat * vNext
        if java.lang.Long.compareUnsigned(ph, rhat) > 0 ||
          (ph == rhat && java.lang.Long.compareUnsigned(pl, ujn2) > 0)
        then
          qhat -= 1
          val r2 = rhat + vTop
          correcting = java.lang.Long.compareUnsigned(r2, rhat) >= 0 // a carry out means r̂ ≥ 2^64: stop
          rhat = r2
        else correcting = false
      // D4: un[j, j + n] −= q̂ · vn[0, n).
      var mulCarry = 0L
      var borrow = 0L
      i = 0
      while i < n do
        val vi = s(Vn + i)
        val pl = qhat * vi
        val pl2 = pl + mulCarry
        mulCarry = Math.unsignedMultiplyHigh(qhat, vi) + ltU(pl2, pl)
        val t = s(Un + i + j)
        val d1 = t - pl2
        val d2 = d1 - borrow
        borrow = ltU(t, pl2) | ltU(d1, borrow)
        s(Un + i + j) = d2
        i += 1
      val top = s(Un + j + n)
      val top1 = top - mulCarry
      s(Un + j + n) = top1 - borrow
      // D5, D6: a borrow out of the window means q̂ was one too large: add the divisor back (L07).
      if (ltU(top, mulCarry) | ltU(top1, borrow)) != 0L then
        qhat -= 1
        var carry = 0L
        i = 0
        while i < n do
          val t = s(Un + i + j)
          val s1 = t + s(Vn + i)
          val s2 = s1 + carry
          carry = ltU(s1, t) | ltU(s2, s1)
          s(Un + i + j) = s2
          i += 1
        s(Un + j + n) = s(Un + j + n) + carry // the carry out cancels the borrow
      if storeQ then s(Qt + j) = qhat
      j -= 1

    // D8: unnormalise the remainder, un[0, n), into the low limbs; it is below the divisor, so un[n] is zero.
    i = 0
    while i < n - 1 do
      s(Un + i) = (s(Un + i) >>> sh) | spillRight(s(Un + i + 1), sh)
      i += 1
    s(Un + n - 1) = s(Un + n - 1) >>> sh
    i = n
    while i < 4 do
      s(Un + i) = 0L
      i += 1

  // ── Array kernels: the members built on Algorithm D (§3) ────────────────────────────────────────────────────────

  /** Writes the divisor or modulus limbs into `vn`. */
  inline def setDivisor(s: Array[Long], v0: Long, v1: Long, v2: Long, v3: Long): Unit =
    s(Vn) = v0
    s(Vn + 1) = v1
    s(Vn + 2) = v2
    s(Vn + 3) = v3

  /** Writes the two's-complement negation of a0..a3 into s[off, off + 4): the |a| of SDIV and SMOD. An ordinary method,
    * so the continuation below is the only lambda and is beta-reduced into it.
    */
  def setNeg(s: Array[Long], off: Int, a0: Long, a1: Long, a2: Long, a3: Long): Unit =
    neg(a0, a1, a2, a3) { (r0, r1, r2, r3) =>
      s(off) = r0
      s(off + 1) = r1
      s(off + 2) = r2
      s(off + 3) = r3
    }

  /** Writes a dividend into `un` [0, 4). */
  inline def setDividend(s: Array[Long], u0: Long, u1: Long, u2: Long, u3: Long): Unit =
    s(Un) = u0
    s(Un + 1) = u1
    s(Un + 2) = u2
    s(Un + 3) = u3

  /** Unsigned u / v (`storeQ`: quotient at s[Qt, Qt + 4)) or u mod v (remainder at s[Un, Un + 4)), for v ≠ 0. */
  def divmod(
      s: Array[Long],
      u0: Long,
      u1: Long,
      u2: Long,
      u3: Long,
      v0: Long,
      v1: Long,
      v2: Long,
      v3: Long,
      storeQ: Boolean
  ): Unit =
    setDividend(s, u0, u1, u2, u3)
    setDivisor(s, v0, v1, v2, v3)
    udivrem(s, Un, 4, storeQ)

  /** MULMOD (§3.1; R-4), for N ≠ 0: the full 512-bit product a·b into `prod`, then reduced by Algorithm D,
    * remainder-only (8 by n, or 4 by n when the high half is zero: [[udivrem]] counts the significant limbs). No limb
    * is dropped before the reduction (E17). The result is at s[Un, Un + 4).
    */
  def mulmod(
      s: Array[Long],
      a0: Long,
      a1: Long,
      a2: Long,
      a3: Long,
      b0: Long,
      b1: Long,
      b2: Long,
      b3: Long,
      n0: Long,
      n1: Long,
      n2: Long,
      n3: Long
  ): Unit =
    // The operands sit in un and vn while the schoolbook 4 × 4 accumulates into prod.
    setDividend(s, a0, a1, a2, a3)
    setDivisor(s, b0, b1, b2, b3)
    var k = 0
    while k < 8 do
      s(Prod + k) = 0L
      k += 1
    var i = 0
    while i < 4 do
      val ai = s(Un + i)
      var carry = 0L
      var j = 0
      while j < 4 do
        val bj = s(Vn + j)
        val lo = ai * bj
        val t = s(Prod + i + j)
        val l2 = lo + t
        val l3 = l2 + carry
        // a_i·b_j + t + carry ≤ 2^128 − 1, so the high half cannot overflow.
        carry = Math.unsignedMultiplyHigh(ai, bj) + ltU(l2, lo) + ltU(l3, l2)
        s(Prod + i + j) = l3
        j += 1
      s(Prod + i + 4) = carry
      i += 1
    setDivisor(s, n0, n1, n2, n3)
    udivrem(s, Prod, 8, storeQ = false)

  /** ADDMOD (§3.2; R-4), for N ≠ 0: a′ = a mod N into `prod` [18, 22), b′ = b mod N into [22, 26), both by Algorithm D
    * remainder-only (an operand below N comes back unchanged); then s = a′ + b′ with its carry kept, and s − N when
    * there is a carry or s ≥ N. Exact, because a′ + b′ < 2N (E14–E16, L11). The result is at s[Un, Un + 4).
    */
  def addmod(
      s: Array[Long],
      a0: Long,
      a1: Long,
      a2: Long,
      a3: Long,
      b0: Long,
      b1: Long,
      b2: Long,
      b3: Long,
      n0: Long,
      n1: Long,
      n2: Long,
      n3: Long
  ): Unit =
    divmod(s, a0, a1, a2, a3, n0, n1, n2, n3, storeQ = false)
    s(Prod) = s(Un)
    s(Prod + 1) = s(Un + 1)
    s(Prod + 2) = s(Un + 2)
    s(Prod + 3) = s(Un + 3)
    divmod(s, b0, b1, b2, b3, n0, n1, n2, n3, storeQ = false) // vn is normalised by a reduction: rewritten here
    s(Prod2) = s(Un)
    s(Prod2 + 1) = s(Un + 1)
    s(Prod2 + 2) = s(Un + 2)
    s(Prod2 + 3) = s(Un + 3)
    val x0 = s(Prod)
    val x1 = s(Prod + 1)
    val x2 = s(Prod + 2)
    val x3 = s(Prod + 3)
    val y0 = s(Prod2)
    val y1 = s(Prod2 + 1)
    val y2 = s(Prod2 + 2)
    val y3 = s(Prod2 + 3)
    val r0 = x0 + y0
    val c0 = carryOut(x0, y0, r0)
    val r1 = x1 + y1 + c0
    val c1 = carryOut(x1, y1, r1)
    val r2 = x2 + y2 + c1
    val c2 = carryOut(x2, y2, r2)
    val r3 = x3 + y3 + c2
    val carry = carryOut(x3, y3, r3)
    if carry != 0L || compareU(r0, r1, r2, r3, n0, n1, n2, n3) >= 0 then
      // s − N mod 2^256: with a carry the true sum is s + 2^256, and s + 2^256 − N < N, so the wrap is exact.
      val d0 = r0 - n0
      val e0 = borrowOut(r0, n0, d0)
      val d1 = r1 - n1 - e0
      val e1 = borrowOut(r1, n1, d1)
      val d2 = r2 - n2 - e1
      val e2 = borrowOut(r2, n2, d2)
      setDividend(s, d0, d1, d2, r3 - n3 - e2)
    else setDividend(s, r0, r1, r2, r3)

  /** EXP (R-2): base^e mod 2^256 by right-to-left square-and-multiply over the bits of e up to its bit length, every
    * multiply truncated. The base is kept in `un` [0, 4) and the accumulator in `un` [4, 8) ([[ExpAcc]]); e = 0 leaves
    * the accumulator at 1 (E19: 0^0 = 1).
    */
  def exp(s: Array[Long], a0: Long, a1: Long, a2: Long, a3: Long, e0: Long, e1: Long, e2: Long, e3: Long): Unit =
    setDividend(s, a0, a1, a2, a3)
    s(ExpAcc) = 1L
    s(ExpAcc + 1) = 0L
    s(ExpAcc + 2) = 0L
    s(ExpAcc + 3) = 0L
    val bits = 256 - numberOfLeadingZeros(e0, e1, e2, e3)
    var i = 0
    while i < bits do
      val limb = i >>> 6
      val e = if limb == 0 then e0 else if limb == 1 then e1 else if limb == 2 then e2 else e3
      if ((e >>> (i & 63)) & 1L) != 0L then
        mul(s(ExpAcc), s(ExpAcc + 1), s(ExpAcc + 2), s(ExpAcc + 3), s(Un), s(Un + 1), s(Un + 2), s(Un + 3)) {
          (r0, r1, r2, r3) =>
            s(ExpAcc) = r0
            s(ExpAcc + 1) = r1
            s(ExpAcc + 2) = r2
            s(ExpAcc + 3) = r3
        }
      if i + 1 < bits then
        mul(s(Un), s(Un + 1), s(Un + 2), s(Un + 3), s(Un), s(Un + 1), s(Un + 2), s(Un + 3))((r0, r1, r2, r3) =>
          setDividend(s, r0, r1, r2, r3)
        )
      i += 1
