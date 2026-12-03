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

  /** The first long of the word at depth `i`. */
  private inline def at(i: Int): Int = (top - 1 - i) << 2

  private inline def inRange(i: Int): Boolean = i >= 0 && i < top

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
  private inline def ensure(n: Int): Unit =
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

  // ── Identity ─────────────────────────────────────────────────────────────────────────────────────────────────

  /** Value equality over the live words; `maxSize` is ignored, as before. */
  override def equals(that: Any): Boolean =
    that match // §3h: FORGE-confirmed — java.lang.Object.equals signature is fixed by JVM
      case that: Stack =>
        that.top == top && java.util.Arrays.equals(words, 0, top << 2, that.words, 0, top << 2)
      case _ => false

  // Bottom-first, as the Vector the List-backed stack replaced was held: the same value as before for the same words.
  override def hashCode(): Int = toSeqBottomFirst.hashCode

  override def toString: String =
    toSeq.mkString("Stack(", ",", ")")
