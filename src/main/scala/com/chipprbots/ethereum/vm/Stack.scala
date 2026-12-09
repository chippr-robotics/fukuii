package com.chipprbots.ethereum.vm

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.domain.UInt256Kernels

object Stack:

  /** Stack max size as defined in the YP (9.1)
    */
  val DefaultMaxSize = 1024

  /** Words a new stack has room for before it first grows (data-model §5.1). */
  private[vm] val InitialCapacity = 16

  /** Words the EIP-8037 checkpoint holds at least: the largest `delta` of any instruction. */
  private val CheckpointWords = 7

  /** The checkpoint buffer before its first use: no frame pays for it unless it arms a checkpoint. */
  private val NoLongs: Array[Long] = new Array[Long](0)

  def empty(maxSize: Int = DefaultMaxSize): Stack =
    new Stack(new Array[Long](4 * math.min(InitialCapacity, math.max(maxSize, 0))), 0, maxSize)

  /** A stack holding `words`, the LAST on top: the order `push(Seq)` takes. For tests and fixtures. */
  def of(words: UInt256*): Stack =
    val stack = empty()
    stack.push(words)
    stack

/** The EVM's word stack (spec 021 S3; data-model §5, contracts/word-stack.md).
  *
  * One `Array[Long]`, four little-endian limbs per word, slot-major: slot `s` is longs `[4s, 4s + 3]`, limb 0 first.
  * Slot 0 is the bottom; depth `i` (0 = the top, as every accessor counts) is slot `top - 1 - i`. Capacity starts at 16
  * words and doubles on a push that needs it, never above `maxSize`; longs at or beyond `4 * top` are garbage and
  * nothing reads them. No two slots share storage: a word pushed, popped, peeked or duplicated is copied.
  *
  * '''Mutable, and shared.''' A frame's `ProgramState` copies all hold the same `Stack`, and `exec` changes it in
  * place. So:
  *   - gas functions and other pre-instruction reads use only the read-only accessors (Rule P);
  *   - `exec` reads, runs every check whose error carries the pre-instruction stack, and only then mutates (Rule V);
  *   - the EIP-8037 shortfall after `exec` restores the operands from `checkpoint` (`OpCode.execute`);
  *   - a tracer gets a `snapshot()` as `prevState.stack` (`VM.exec`), and never calls a mutator.
  *
  * Lenient as before: an accessor out of range reads `Zero`, `pop` of an empty stack gives `Zero`, and a push onto a
  * full stack, a `dup`, `swap` or `exchange` out of range, or a `drop` of more than `size`, changes nothing.
  * `OpCode.execute` checks the bounds before any of them matter.
  */
final class Stack private (private var words: Array[Long], private var top: Int, val maxSize: Int):

  /** The checkpoint's words (allocated on first use), its count and the `top` it was taken at (-1: none armed). */
  private var ckpt: Array[Long] = Stack.NoLongs
  private var ckptWords: Int = 0
  private var ckptTop: Int = -1

  def size: Int = top

  // Plain private methods, not `private inline`, here and for the slot writers `put`, `putBool` and `putFrom` below
  // (S3 review, M10): an inline method that reads private state makes the compiler emit a public `inline$` accessor
  // for it. They are small enough for the JIT to inline at every caller (WordStackAllocationSpec stays at 0 bytes).

  /** The first long of the word at depth `i`. */
  private def at(i: Int): Int = (top - 1 - i) << 2

  private def inRange(i: Int): Boolean = i >= 0 && i < top

  // ── Read-only accessors (contracts/word-stack.md §1) ────────────────────────────────────────────────────────────

  /** The word at depth `i`, as a new `UInt256` independent of the stack. */
  def peek(i: Int): UInt256 =
    if inRange(i) then
      val b = at(i)
      UInt256.fromLimbs(words(b), words(b + 1), words(b + 2), words(b + 3))
    else UInt256.Zero

  /** The word at depth `i` is zero (the full word). */
  def isZeroAt(i: Int): Boolean =
    if inRange(i) then
      val b = at(i)
      UInt256Kernels.isZero(words(b), words(b + 1), words(b + 2), words(b + 3))
    else true

  /** `toInt` of the word at depth `i`: its low 31 bits. */
  def int31At(i: Int): Int = if inRange(i) then words(at(i)).toInt & Int.MaxValue else 0

  /** The word at depth `i` is below 2^31, so `int31At` is exact. */
  def isValidIntAt(i: Int): Boolean =
    if inRange(i) then
      val b = at(i)
      (words(b + 1) | words(b + 2) | words(b + 3)) == 0L && (words(b) >>> 31) == 0L
    else true

  /** `byteSize` of the word at depth `i` (EXP's gas). */
  def byteSizeAt(i: Int): Int =
    if !inRange(i) then 0
    else
      val b = at(i)
      if UInt256Kernels.isZero(words(b), words(b + 1), words(b + 2), words(b + 3)) then 0
      else (256 - UInt256Kernels.numberOfLeadingZeros(words(b), words(b + 1), words(b + 2), words(b + 3)) + 7) / 8

  /** The address in the low 20 bytes of the word at depth `i`. */
  def addressAt(i: Int): Address = Address(peek(i))

  /** Limb `k` (0 = least significant, 3 = most) of the word at depth `i`, `0` out of range: how memory reads a word
    * from its slot without a `UInt256` (MSTORE, MSTORE8; spec 021 S4, `Memory.storeWordFrom`).
    */
  def limbAt(i: Int, k: Int): Long = if inRange(i) && k >= 0 && k < 4 then words(at(i) + k) else 0L

  /** The words, top first, as an owned copy: later changes to the stack do not show in it. */
  def toSeq: Seq[UInt256] =
    var acc: List[UInt256] = Nil
    var s = 0
    while s < top do
      val b = s << 2
      acc = UInt256.fromLimbs(words(b), words(b + 1), words(b + 2), words(b + 3)) :: acc
      s += 1
    acc

  /** `toSeq.reverse` built in one pass: the words bottom first, as an owned copy (go-ethereum's structLog order). */
  def toSeqBottomFirst: Seq[UInt256] =
    var acc: List[UInt256] = Nil
    var s = top - 1
    while s >= 0 do
      val b = s << 2
      acc = UInt256.fromLimbs(words(b), words(b + 1), words(b + 2), words(b + 3)) :: acc
      s -= 1
    acc

  /** A separate stack holding the live words: what a tracer gets as `prevState.stack`. */
  def snapshot(): Stack =
    val capacity = math.max(math.min(Stack.InitialCapacity, maxSize), top)
    new Stack(java.util.Arrays.copyOf(words, 4 * capacity), top, maxSize)

  // ── Mutators (`exec`, `execAndSpendGas` and `OpCode.execute` only; contracts/word-stack.md §2) ─────────────────

  /** Room for `n` words. */
  private def ensure(n: Int): Unit =
    if 4 * n > words.length then grow(n)

  private def grow(n: Int): Unit =
    val doubled = math.max(words.length >>> 2, 1) * 2
    val capacity = math.max(math.min(doubled, maxSize), n)
    words = java.util.Arrays.copyOf(words, 4 * capacity)

  /** Pushes the word with limbs (w0, w1, w2, w3); ignored on a full stack. */
  private[vm] def pushLimbs(w0: Long, w1: Long, w2: Long, w3: Long): Unit =
    if top < maxSize then
      ensure(top + 1)
      val b = top << 2
      words(b) = w0
      words(b + 1) = w1
      words(b + 2) = w2
      words(b + 3) = w3
      top += 1

  private[vm] def push(word: UInt256): Unit = pushLimbs(word.w0, word.w1, word.w2, word.w3)

  private[vm] def pushZero(): Unit = pushLimbs(0L, 0L, 0L, 0L)

  /** Pushes `ws`, the last on top; all or nothing: ignored if they do not all fit (as before). */
  private[vm] def push(ws: Seq[UInt256]): Unit =
    if top + ws.length <= maxSize then
      val it = ws.iterator
      while it.hasNext do push(it.next())

  /** Removes and returns the top word; `Zero` on an empty stack, which is left unchanged. */
  private[vm] def pop(): UInt256 =
    if top == 0 then UInt256.Zero
    else
      val w = peek(0)
      top -= 1
      w

  /** Removes the top `n` words; unchanged unless 0 <= n <= size. */
  private[vm] def drop(n: Int): Unit =
    if n >= 0 && n <= top then top -= n

  /** Copies the word at depth `i` to the top. Unchanged if `i` is out of range or the stack is full. */
  private[vm] def dup(i: Int): Unit =
    if i >= 0 && i < top && top < maxSize then
      ensure(top + 1)
      val src = at(i)
      val dst = top << 2
      words(dst) = words(src)
      words(dst + 1) = words(src + 1)
      words(dst + 2) = words(src + 2)
      words(dst + 3) = words(src + 3)
      top += 1

  /** Exchanges the top word with the one at depth `i`. Unchanged unless 0 < i < size. */
  private[vm] def swap(i: Int): Unit =
    if i > 0 && i < top then exchangeSlots(at(0), at(i))

  /** Exchanges the words at depths `i` and `j`; `swap(j)` is `exchange(0, j)`. Unchanged unless 0 <= i < j < size
    * (EIP-8024 EXCHANGE: i and j are its n and m, 1 <= n < m <= 29).
    */
  private[vm] def exchange(i: Int, j: Int): Unit =
    if i >= 0 && j > i && j < top then exchangeSlots(at(i), at(j))

  private def exchangeSlots(a: Int, b: Int): Unit =
    var k = 0
    while k < 4 do
      val t = words(a + k)
      words(a + k) = words(b + k)
      words(b + k) = t
      k += 1

  // ── The EIP-8037 checkpoint (data-model §5.4) ────────────────────────────────────────────────────────────────

  /** Saves the top `n` words and the size, for [[rollback]]. Overwrites an earlier checkpoint. Armed only by
    * `OpCode.execute`, only when the instruction's state-gas delta is positive (SSTORE and SELFDESTRUCT, from
    * Amsterdam), so never on ETC (F07).
    */
  private[vm] def checkpoint(n: Int): Unit =
    val count = math.min(math.max(n, 0), top)
    if ckpt.length < 4 * count then ckpt = new Array[Long](4 * math.max(count, Stack.CheckpointWords))
    System.arraycopy(words, (top - count) << 2, ckpt, 0, count << 2)
    ckptWords = count
    ckptTop = top

  /** Restores the words and the size [[checkpoint]] saved: the EIP-8037 shortfall after `exec`, in the same step. */
  private[vm] def rollback(): Unit =
    if ckptTop >= 0 then
      ensure(ckptTop)
      System.arraycopy(ckpt, 0, words, (ckptTop - ckptWords) << 2, ckptWords << 2)
      top = ckptTop
      ckptTop = -1

  /** Disarms the checkpoint: `OpCode.execute` once the state charge it guarded is met (beacon B3). */
  private[vm] def clearCheckpoint(): Unit =
    ckptTop = -1

  // ── In-place arithmetic (T074; data-model §2.3, §5.3): the UInt256Kernels on the stack's own slots ────────────────
  //
  // DC-3: no BigInt, BigInteger, toBigInt or toSign inside the fence (check_uint256_bigint.sh, T075). DC-5: no closure
  // (check_no_closures.sh on vm/Stack*): every kernel takes an inline continuation, beta-reduced into the method, and
  // the kernels' by-value operands are read before the continuation writes. The operands are the opcode's, in its pop
  // order: `a` at depth 0, `b` at depth 1, `c` at depth 2. The result goes to the deepest operand's slot, and `top`
  // drops by the operand count less one. Each method mirrors its `UInt256` member line for line;
  // WordStackKernelDifferentialSpec checks every one against the member. `OpCode.execute` has checked the depth.

  // DC-3 arithmetic
  /** The heavy kernels' scratch, `UInt256Kernels.ScratchLimbs` longs, allocated on this frame's first DIV, SDIV, MOD,
    * SMOD, ADDMOD, MULMOD or EXP. Reused without clearing: a garbage-prefilled scratch gives the same results (T029).
    */
  private var scratch: Array[Long] = Stack.NoLongs

  private def scratchArray(): Array[Long] =
    if scratch.length == 0 then scratch = new Array[Long](UInt256Kernels.ScratchLimbs)
    scratch

  private def put(d: Int, r0: Long, r1: Long, r2: Long, r3: Long): Unit =
    words(d) = r0
    words(d + 1) = r1
    words(d + 2) = r2
    words(d + 3) = r3

  private def putBool(d: Int, v: Boolean): Unit = put(d, if v then 1L else 0L, 0L, 0L, 0L)

  /** The four limbs at `src` of the scratch, into the slot at `d`. */
  private def putFrom(d: Int, s: Array[Long], src: Int): Unit =
    put(d, s(src), s(src + 1), s(src + 2), s(src + 3))

  /** ISZERO. */
  private[vm] def isZeroInPlace(): Unit =
    val a = at(0)
    putBool(a, UInt256Kernels.isZero(words(a), words(a + 1), words(a + 2), words(a + 3)))

  /** NOT. */
  private[vm] def notInPlace(): Unit =
    val a = at(0)
    UInt256Kernels.not(words(a), words(a + 1), words(a + 2), words(a + 3))((r0, r1, r2, r3) => put(a, r0, r1, r2, r3))

  /** CLZ (EIP-7939): the leading zero bits, 256 for zero. */
  private[vm] def clzInPlace(): Unit =
    val a = at(0)
    put(a, UInt256Kernels.numberOfLeadingZeros(words(a), words(a + 1), words(a + 2), words(a + 3)).toLong, 0L, 0L, 0L)

  /** ADD: a + b mod 2^256. */
  private[vm] def addInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    UInt256Kernels.add(
      words(a),
      words(a + 1),
      words(a + 2),
      words(a + 3),
      words(b),
      words(b + 1),
      words(b + 2),
      words(b + 3)
    )((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
    top -= 1

  /** MUL: a * b mod 2^256. */
  private[vm] def mulInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    UInt256Kernels.mul(
      words(a),
      words(a + 1),
      words(a + 2),
      words(a + 3),
      words(b),
      words(b + 1),
      words(b + 2),
      words(b + 3)
    )((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
    top -= 1

  /** SUB: a - b mod 2^256. */
  private[vm] def subInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    UInt256Kernels.sub(
      words(a),
      words(a + 1),
      words(a + 2),
      words(a + 3),
      words(b),
      words(b + 1),
      words(b + 2),
      words(b + 3)
    )((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
    top -= 1

  /** AND. */
  private[vm] def andInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    UInt256Kernels.and(
      words(a),
      words(a + 1),
      words(a + 2),
      words(a + 3),
      words(b),
      words(b + 1),
      words(b + 2),
      words(b + 3)
    )((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
    top -= 1

  /** OR. */
  private[vm] def orInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    UInt256Kernels.or(
      words(a),
      words(a + 1),
      words(a + 2),
      words(a + 3),
      words(b),
      words(b + 1),
      words(b + 2),
      words(b + 3)
    )((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
    top -= 1

  /** XOR. */
  private[vm] def xorInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    UInt256Kernels.xor(
      words(a),
      words(a + 1),
      words(a + 2),
      words(a + 3),
      words(b),
      words(b + 1),
      words(b + 2),
      words(b + 3)
    )((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
    top -= 1

  /** LT: a < b, unsigned. */
  private[vm] def ltInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    putBool(
      b,
      UInt256Kernels.lt(
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3)
      )
    )
    top -= 1

  /** GT: a > b, unsigned. */
  private[vm] def gtInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    putBool(
      b,
      UInt256Kernels.gt(
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3)
      )
    )
    top -= 1

  /** SLT: a < b, two's complement. */
  private[vm] def sltInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    putBool(
      b,
      UInt256Kernels.slt(
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3)
      )
    )
    top -= 1

  /** SGT: a > b, two's complement. */
  private[vm] def sgtInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    putBool(
      b,
      UInt256Kernels.sgt(
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3)
      )
    )
    top -= 1

  /** EQ. */
  private[vm] def eqInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    putBool(
      b,
      UInt256Kernels.eqLimbs(
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3)
      )
    )
    top -= 1

  /** SIGNEXTEND: b sign-extended from byte a; an index of 31 or more leaves b as it is (E23, E24). */
  private[vm] def signExtendInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if !UInt256Kernels.isAtLeast(words(a), words(a + 1), words(a + 2), words(a + 3), 31L) then
      UInt256Kernels.signExtend(words(b), words(b + 1), words(b + 2), words(b + 3), words(a).toInt)((r0, r1, r2, r3) =>
        put(b, r0, r1, r2, r3)
      )
    top -= 1

  /** BYTE: byte a of b, counted from the most significant; Zero for an index of 32 or more (E25). */
  private[vm] def byteInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isAtLeast(words(a), words(a + 1), words(a + 2), words(a + 3), 32L) then put(b, 0L, 0L, 0L, 0L)
    else
      UInt256Kernels.byte(words(b), words(b + 1), words(b + 2), words(b + 3), words(a).toInt)((r0, r1, r2, r3) =>
        put(b, r0, r1, r2, r3)
      )
    top -= 1

  /** SHL: b << a; a shift of 256 or more gives Zero (EIP-145). */
  private[vm] def shlInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isWideShift(words(a), words(a + 1), words(a + 2), words(a + 3)) then put(b, 0L, 0L, 0L, 0L)
    else
      UInt256Kernels.shl(words(b), words(b + 1), words(b + 2), words(b + 3), words(a).toInt)((r0, r1, r2, r3) =>
        put(b, r0, r1, r2, r3)
      )
    top -= 1

  /** SHR: b >>> a; a shift of 256 or more gives Zero (EIP-145). */
  private[vm] def shrInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isWideShift(words(a), words(a + 1), words(a + 2), words(a + 3)) then put(b, 0L, 0L, 0L, 0L)
    else
      UInt256Kernels.shr(words(b), words(b + 1), words(b + 2), words(b + 3), words(a).toInt)((r0, r1, r2, r3) =>
        put(b, r0, r1, r2, r3)
      )
    top -= 1

  /** SAR: b >> a, arithmetic; a shift of 256 or more gives the sign fill (EIP-145). */
  private[vm] def sarInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isWideShift(words(a), words(a + 1), words(a + 2), words(a + 3)) then
      val fill = words(b + 3) >> 63
      put(b, fill, fill, fill, fill)
    else
      UInt256Kernels.sar(words(b), words(b + 1), words(b + 2), words(b + 3), words(a).toInt)((r0, r1, r2, r3) =>
        put(b, r0, r1, r2, r3)
      )
    top -= 1

  /** DIV: a / b, unsigned; Zero for b = 0 (UInt256.div). */
  private[vm] def divInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isZero(words(b), words(b + 1), words(b + 2), words(b + 3)) then put(b, 0L, 0L, 0L, 0L)
    else
      val s = scratchArray()
      UInt256Kernels.divmod(
        s,
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3),
        storeQ = true
      )
      putFrom(b, s, UInt256Kernels.Qt)
    top -= 1

  /** MOD: a mod b, unsigned; Zero for b = 0 (UInt256.mod). */
  private[vm] def modInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isZero(words(b), words(b + 1), words(b + 2), words(b + 3)) then put(b, 0L, 0L, 0L, 0L)
    else
      val s = scratchArray()
      UInt256Kernels.divmod(
        s,
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3),
        storeQ = false
      )
      putFrom(b, s, UInt256Kernels.Un)
    top -= 1

  /** SDIV: |a| / |b|, negated iff the signs differ; Zero for b = 0 (UInt256.sdiv). */
  private[vm] def sdivInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isZero(words(b), words(b + 1), words(b + 2), words(b + 3)) then put(b, 0L, 0L, 0L, 0L)
    else
      val s = scratchArray()
      val negA = words(a + 3) < 0L
      val negB = words(b + 3) < 0L
      if negA then UInt256Kernels.setNeg(s, UInt256Kernels.Un, words(a), words(a + 1), words(a + 2), words(a + 3))
      else UInt256Kernels.setDividend(s, words(a), words(a + 1), words(a + 2), words(a + 3))
      if negB then UInt256Kernels.setNeg(s, UInt256Kernels.Vn, words(b), words(b + 1), words(b + 2), words(b + 3))
      else UInt256Kernels.setDivisor(s, words(b), words(b + 1), words(b + 2), words(b + 3))
      UInt256Kernels.udivrem(s, UInt256Kernels.Un, 4, storeQ = true)
      val q = UInt256Kernels.Qt
      if negA != negB then
        UInt256Kernels.neg(s(q), s(q + 1), s(q + 2), s(q + 3))((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
      else putFrom(b, s, q)
    top -= 1

  /** SMOD: |a| mod |b|, negated iff a is negative; Zero for b = 0 (UInt256.smod). */
  private[vm] def smodInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    if UInt256Kernels.isZero(words(b), words(b + 1), words(b + 2), words(b + 3)) then put(b, 0L, 0L, 0L, 0L)
    else
      val s = scratchArray()
      val negA = words(a + 3) < 0L
      if negA then UInt256Kernels.setNeg(s, UInt256Kernels.Un, words(a), words(a + 1), words(a + 2), words(a + 3))
      else UInt256Kernels.setDividend(s, words(a), words(a + 1), words(a + 2), words(a + 3))
      if words(b + 3) < 0L then
        UInt256Kernels.setNeg(s, UInt256Kernels.Vn, words(b), words(b + 1), words(b + 2), words(b + 3))
      else UInt256Kernels.setDivisor(s, words(b), words(b + 1), words(b + 2), words(b + 3))
      UInt256Kernels.udivrem(s, UInt256Kernels.Un, 4, storeQ = false)
      val r = UInt256Kernels.Un
      if negA then UInt256Kernels.neg(s(r), s(r + 1), s(r + 2), s(r + 3))((r0, r1, r2, r3) => put(b, r0, r1, r2, r3))
      else putFrom(b, s, r)
    top -= 1

  /** EXP: a ** b mod 2^256; 0 ** 0 = 1 (UInt256.**). */
  private[vm] def expInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    val s = scratchArray()
    UInt256Kernels.exp(
      s,
      words(a),
      words(a + 1),
      words(a + 2),
      words(a + 3),
      words(b),
      words(b + 1),
      words(b + 2),
      words(b + 3)
    )
    putFrom(b, s, UInt256Kernels.ExpAcc)
    top -= 1

  /** ADDMOD: (a + b) mod c, with no wrap first; Zero for c = 0 (UInt256.addmod). */
  private[vm] def addModInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    val c = at(2)
    if UInt256Kernels.isZero(words(c), words(c + 1), words(c + 2), words(c + 3)) then put(c, 0L, 0L, 0L, 0L)
    else
      val s = scratchArray()
      UInt256Kernels.addmod(
        s,
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3),
        words(c),
        words(c + 1),
        words(c + 2),
        words(c + 3)
      )
      putFrom(c, s, UInt256Kernels.Un)
    top -= 2

  /** MULMOD: (a * b) mod c over the full 512-bit product; Zero for c = 0 (UInt256.mulmod). */
  private[vm] def mulModInPlace(): Unit =
    val a = at(0)
    val b = at(1)
    val c = at(2)
    if UInt256Kernels.isZero(words(c), words(c + 1), words(c + 2), words(c + 3)) then put(c, 0L, 0L, 0L, 0L)
    else
      val s = scratchArray()
      UInt256Kernels.mulmod(
        s,
        words(a),
        words(a + 1),
        words(a + 2),
        words(a + 3),
        words(b),
        words(b + 1),
        words(b + 2),
        words(b + 3),
        words(c),
        words(c + 1),
        words(c + 2),
        words(c + 3)
      )
      putFrom(c, s, UInt256Kernels.Un)
    top -= 2

  /** PUSH1..PUSH32: the `n` bytes of `program` from `from`, big-endian, straight into a new slot. Bytes past the end of
    * the code read as zero, in the low-order positions, as `Program.immediate` does (W01). Ignored on a full stack.
    */
  private[vm] def pushImmediate(program: Program, from: Int, n: Int): Unit =
    var w0 = 0L
    var w1 = 0L
    var w2 = 0L
    var w3 = 0L
    var k = 0
    while k < n do
      val j = n - 1 - k // the byte's significance, 0 = least significant
      val v = (program.getByte(from + k) & 0xff).toLong << ((j & 7) << 3)
      (j >>> 3) match
        case 0 => w0 |= v
        case 1 => w1 |= v
        case 2 => w2 |= v
        case _ => w3 |= v
      k += 1
    pushLimbs(w0, w1, w2, w3)
  // DC-3 end

  // ── Identity ─────────────────────────────────────────────────────────────────────────────────────────────────

  /** Value equality over the live words; `maxSize` is ignored, as before. */
  override def equals(that: Any): Boolean =
    that match // §3h: FORGE-confirmed — java.lang.Object.equals signature is fixed by JVM
      case that: Stack =>
        that.top == top && java.util.Arrays.equals(words, 0, top << 2, that.words, 0, top << 2)
      case _ => false

  // Bottom first: the value the List-backed stack (and the Vector-backed one before it) gave for the same words.
  override def hashCode(): Int = toSeqBottomFirst.hashCode

  override def toString: String =
    toSeq.mkString("Stack(", ",", ")")
