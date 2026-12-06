package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto.kec256ZeroPadded
import com.chipprbots.ethereum.domain.UInt256

object Memory:

  /** A new, empty buffer for one frame. No array is allocated until the first write. */
  def empty: Memory = new Memory(NoBytes, 0, 0)

  /** The "no buffer yet" array: zero-length, so the first write always allocates, and nothing ever views it. */
  private val NoBytes: Array[Byte] = new Array[Byte](0)

  /** The largest array the JVM allocates. A write past it is unreachable: memory near 2^31 bytes costs about 2^43 gas
    * (8.8 · 10^12; part A §5a).
    */
  private val MaxArrayLength: Int = Int.MaxValue - 8

  /** The smallest buffer a write allocates. */
  private val MinCapacity: Int = 1024

  /** One page of zeros, shared by every zero run a read returns — process-wide, so it must never be written.
    *
    * The backing array is one byte longer than the page, so no view handed out is the whole array: Pekko's
    * `toArrayUnsafe()` and `compact` return the backing array itself only for a full-length ByteString, and a view of
    * exactly `ZeroPageSize` bytes would otherwise be one. Every other ByteString accessor copies (`toArray`,
    * `copyToArray`) or is read-only (`asByteBuffer`). The frame's buffer applies the same rule (B7, below).
    */
  private val ZeroPageSize = 1 << 20
  private val zeroPage: ByteString =
    ByteString.fromArrayUnsafe(new Array[Byte](ZeroPageSize + 1), 0, ZeroPageSize)

  /** `size` zero bytes as views of the shared page: no byte array is allocated, whatever the size.
    *
    * Why: a CALL's input is a read of the caller's memory, and it stays reachable for as long as the callee runs.
    * ethereum/tests `static_Call1MB1024Calldepth` (d1) passes 1,000,000 bytes of never-written memory down every level
    * of a ~550-deep STATICCALL recursion; materialising each input kept ~550 MB live and killed hive's `-Xmx512m`
    * client with `OutOfMemoryError` at chain import. The content is the same zero bytes either way.
    */
  private def zeros(size: Int): ByteString =
    if size <= ZeroPageSize then zeroPage.take(size)
    else
      val pages = ByteString.newBuilder
      var left = size
      while left > 0 do
        val n = math.min(left, ZeroPageSize)
        pages ++= zeroPage.take(n)
        left -= n
      pages.result()

/** The EVM memory of one frame: a mutable buffer (spec 021 S4; G-6, FR-012; contracts/memory.md, data-model.md §8).
  *
  * {{{
  * [0, written)        stored bytes (may contain zeros)
  * [written, buf.len)  spare capacity: always zero
  * [written, size)     logical zero tail: never allocated; reads produce views of the shared zero page
  * }}}
  *
  * '''Why memory is lazy.''' `size` is the EVM memory size in bytes, the highest end touched, NOT rounded to 32 (MSIZE
  * and the gas round it at use). Only writes materialise; reads, `expand` and SHA3 move `size` alone. YP and core-geth
  * charge expansion quadratically, but a large gas limit can legitimately pay for a gigabyte-scale region:
  * ethereum/tests `randomStatetest94` runs SHA3 over ~1.5 GB of never-written memory and expects it to succeed, and an
  * eager representation died with OutOfMemoryError at chain import. Contents, MSIZE and gas are as an eager memory's.
  *
  * '''Why it is mutable.''' The immutable memory before S4 copied its whole stored prefix on every store, so MSTORE was
  * O(memory). Here a store writes in place, the buffer grows by 1.5× (amortised O(1) per byte, at most 50% slack), and
  * only bytes that escape are copied, at the escapes that pay for them (Rule M4).
  *
  * '''Invariants.'''
  *   - Every byte of `buf` at or past `written` is zero; `written <= size <= 2^31 - 1`.
  *   - `buf.length > written` once a write has allocated it (RP-5 B7): no view of `buf` is ever the whole array, so
  *     Pekko's `toArrayUnsafe`, `compact`, `asInputStream` and `++` of adjacent views never hand out `buf` itself.
  *   - One buffer per frame, shared only by that frame's `ProgramState` copies; never pooled (Rule M6).
  *
  * '''Reads.''' `copyOut` returns an owned copy of the stored overlap plus zero-page views; `view` shares `buf` and is
  * valid only while nothing writes this memory: CALL-family input for the duration of `vm.call` (Rule M7). Neither
  * changes `size`; an opcode commits its expansion with `expand(end)` (Rule M5).
  *
  * Offsets and sizes are `Int`s: an opcode converts a word with `toInt` (its low 31 bits) only after `calcGas` has
  * charged for the region, so a non-empty region ends at or below 2^31 - 1 (Rules M1-M3).
  *
  * Related reading:
  * https://solidity.readthedocs.io/en/latest/frequently-asked-questions.html#what-is-the-memory-keyword-what-does-it-do
  * https://github.com/ethereum/go-ethereum/blob/master/core/vm/memory.go
  */
final class Memory private (private var buf: Array[Byte], private var written: Int, private var _size: Int):

  import Memory.zeros

  /** The EVM memory size in bytes, unrounded. */
  def size: Int = _size

  /** The materialised length (`[0, written)`), for the heap checks of tests. */
  private[vm] def writtenLength: Int = written

  /** The buffer's length: 0 before the first write, then always more than `written` (B7). */
  private[vm] def capacity: Int = buf.length

  // ── Growth ──────────────────────────────────────────────────────────────────────────────────────────────────────

  /** Makes `[0, end)` stored, growing the buffer when `end` reaches its length; the new bytes are zero. */
  private def materialise(end: Int): Unit =
    if end > written then
      if end >= buf.length then grow(end)
      written = end

  /** Grows to `max(end + 1, len + len/2, 1024)`: always longer than `end` (B7), amortised O(1) per byte. */
  private def grow(end: Int): Unit =
    if end >= Memory.MaxArrayLength then
      throw new OutOfMemoryError(s"EVM memory write to $end bytes exceeds the JVM array limit")
    val len = buf.length
    val wanted = math.max(math.max(end.toLong + 1, len.toLong + len / 2), Memory.MinCapacity.toLong)
    buf = java.util.Arrays.copyOf(buf, math.min(wanted, Memory.MaxArrayLength.toLong).toInt)

  // ── Commits ─────────────────────────────────────────────────────────────────────────────────────────────────────

  /** `size = max(size, end)`. Callers skip it for a size-zero region (M04). */
  private[vm] def expand(end: Int): Unit = if end > _size then _size = end

  /** Writes `data` at `offset`; an empty `data` is a no-op at any offset (M01). */
  private[vm] def write(offset: Int, data: ByteString): Unit =
    val n = data.length
    if n > 0 then
      val end = offset + n
      materialise(end)
      data.copyToArray(buf, offset, n)
      expand(end)

  /** MSTORE: the word at depth `depth` of `stack`, as 32 big-endian bytes from its limbs, at `offset`. No `UInt256` and
    * no 32-byte `ByteString` (spec 021 S4, word transfer).
    */
  private[vm] def storeWordFrom(offset: Int, stack: Stack, depth: Int): Unit =
    val end = offset + UInt256.Size
    materialise(end)
    putLong(offset, stack.limbAt(depth, 3))
    putLong(offset + 8, stack.limbAt(depth, 2))
    putLong(offset + 16, stack.limbAt(depth, 1))
    putLong(offset + 24, stack.limbAt(depth, 0))
    expand(end)

  /** MSTORE8. */
  private[vm] def storeByte(offset: Int, b: Byte): Unit =
    materialise(offset + 1)
    buf(offset) = b
    expand(offset + 1)

  /** CALLDATACOPY, CODECOPY, EXTCODECOPY, RETURNDATACOPY: `src[from, from + len)` clipped to `size`, then zeros WRITTEN
    * over the rest of `[offset, offset + size)`: the padding overwrites earlier bytes and materialises up to the end
    * (M14), as storing the padded slice did. `size` 0 is a no-op at any offset.
    */
  private[vm] def writePadded(offset: Int, size: Int, src: ByteString, from: Int, len: Int): Unit =
    if size > 0 then
      val n = math.max(0, math.min(math.min(len, size), src.length - from))
      val end = offset + size
      materialise(end)
      if n > 0 then src.slice(from, from + n).copyToArray(buf, offset, n)
      java.util.Arrays.fill(buf, offset + n, end, 0.toByte)
      expand(end)

  /** MCOPY (EIP-5656): memmove of `[src, src + n)` to `[dst, dst + n)`, as if through an intermediate buffer
    * (`System.arraycopy` is specified so), with zeros written where the source lay at or past `written`. `size` covers
    * both regions, as the load-then-store did (M05). n = 0 is a no-op.
    */
  private[vm] def move(dst: Int, src: Int, n: Int): Unit =
    if n > 0 then
      val stored = written // the source bytes at or past this are zero, whatever the destination's write grows
      val end = dst + n
      materialise(end)
      val avail = math.max(0, math.min(src + n, stored) - src)
      if avail > 0 then System.arraycopy(buf, src, buf, dst, avail)
      java.util.Arrays.fill(buf, dst + avail, end, 0.toByte)
      expand(math.max(end, src + n))

  private def putLong(at: Int, v: Long): Unit =
    var k = 0
    while k < 8 do
      buf(at + k) = (v >>> (56 - 8 * k)).toByte
      k += 1

  // ── Reads ───────────────────────────────────────────────────────────────────────────────────────────────────────

  /** MLOAD: the word at `offset`, zeros past `written`, straight into a new top slot of `stack` (word transfer, no
    * `UInt256`); `size` grows to cover it (MLOAD commits within its own step, Rule M5, M13).
    */
  private[vm] def loadWordInto(offset: Int, stack: Stack): Unit =
    stack.pushLimbs(longAt(offset + 24), longAt(offset + 16), longAt(offset + 8), longAt(offset))
    expand(offset + UInt256.Size)

  private def longAt(at: Int): Long =
    var v = 0L
    var k = 0
    while k < 8 do
      val i = at + k
      v = (v << 8) | (if i < written then buf(i) & 0xffL else 0L)
      k += 1
    v

  /** An owned copy of `[offset, offset + n)`: the stored overlap copied, the rest zero-page views. `size` unchanged;
    * empty for n <= 0, whatever the offset.
    *
    * `offset + n` is an `Int` sum, as the immutable memory's was: a region the gas check passed never overflows it, and
    * VmTracer's read after a halted MSTORE at an offset near 2^31 gets what it got before (an overflowed end reads
    * nothing; RP-5 B3).
    */
  def copyOut(offset: Int, n: Int): ByteString =
    if n <= 0 then ByteString.empty
    else
      val end = offset + n
      if end <= written then
        if end <= offset then ByteString.empty
        else ByteString.fromArrayUnsafe(java.util.Arrays.copyOfRange(buf, offset, end))
      else if offset >= written then zeros(n)
      else ByteString.fromArrayUnsafe(java.util.Arrays.copyOfRange(buf, offset, written)) ++ zeros(end - written)

  /** A read-only view of `[offset, offset + n)`: the stored overlap shares `buf`, the rest zero-page views. No copy,
    * and `size` unchanged. Valid only while nothing writes this memory: CALL-family input for the duration of `vm.call`
    * (Rule M7), and in-step reads that keep nothing. Never full-length: `buf.length > written` (B7).
    */
  private[vm] def view(offset: Int, n: Int): ByteString =
    if n <= 0 then ByteString.empty
    else
      val end = offset + n
      if end <= written then
        if end <= offset then ByteString.empty
        else ByteString.fromArrayUnsafe(buf, offset, n)
      else if offset >= written then zeros(n)
      else ByteString.fromArrayUnsafe(buf, offset, written - offset) ++ zeros(end - written)

  /** SHA3: Keccak-256 of `[offset, offset + n)`, `size` unchanged. The stored overlap is copied into the digest's input
    * (`kec256ZeroPadded` takes an array; no `crypto/` change) and the zero tail is streamed, never materialised: a
    * paid-for gigabyte-scale SHA3 (`randomStatetest94`) hashes instead of exhausting the heap.
    */
  def hashRegion(offset: Int, n: Int): Array[Byte] =
    if n <= 0 then kec256ZeroPadded(Memory.NoBytes, 0)
    else
      val stored = if offset >= written then 0 else math.min(offset + n, written) - offset
      val prefix = if stored == 0 then Memory.NoBytes else java.util.Arrays.copyOfRange(buf, offset, offset + stored)
      kec256ZeroPadded(prefix, n - stored)

  /** An independent memory with a copy of `[0, written)` and the same `size`. For tests: `VM.exec` takes none (contract
    * §4, B9).
    */
  def snapshot(): Memory =
    if written == 0 then new Memory(Memory.NoBytes, 0, _size)
    else new Memory(java.util.Arrays.copyOf(buf, written + 1), written, _size)

  // ── Identity ────────────────────────────────────────────────────────────────────────────────────────────────────

  /** Equality is on CONTENT (size and bytes), not on how much of it happens to be materialised or on the capacity. */
  override def equals(that: Any): Boolean = // §3h: FORGE-confirmed — java.lang.Object.equals signature is fixed by JVM
    that match
      case that: Memory =>
        this._size == that._size && java.util.Arrays.equals(buf, 0, trimmedEnd, that.buf, 0, that.trimmedEnd)
      case _ => false

  override def hashCode: Int = 31 * _size + ByteString.fromArrayUnsafe(buf, 0, trimmedEnd).hashCode()

  // Never materialises the zero tail: a memory this class can represent cheaply must not become an OOM when logged.
  override def toString: String =
    val tail = _size - written
    s"${this.getClass.getSimpleName}(${Hex.toHexString(buf, 0, written)}${
        if tail > 0 then s" ++ $tail zero bytes"
        else ""
      })"

  // The end of the stored bytes without trailing zeros: equal for any two materialisations of the same content.
  private def trimmedEnd: Int =
    var end = written
    while end > 0 && buf(end - 1) == 0 do end -= 1
    end
