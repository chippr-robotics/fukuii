package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.kec256ZeroPadded
import com.chipprbots.ethereum.domain.UInt256

/** Spec 021 S4 (T083): the memory under test, driven through S4's API (contracts/memory.md §2), whatever `Memory` is.
  *
  * The memory differential and the M rows call only this class, so the slice's commits migrate the memory construction
  * here, once, and never the generators, the oracle or an expected value (as PinHarness does for the opcode pins).
  *
  * '''From T091''' `Memory` is the per-frame mutable buffer and this class drives it directly. `writePadded`, `move`
  * and `hashRegion` are written out on the buffer's API (a padded write; a read, an expansion over the source and a
  * write; the stored prefix streamed with its zero count) until T094 gives the buffer its own. `heap` reports (written,
  * capacity) for T089's heap check.
  */
final class SubjectMemory private (private val m: Memory):

  def memory: Memory = m

  def size: Int = m.size

  def write(offset: Int, src: ByteString): Unit = m.write(offset, src)

  /** `src[from, from + len)` clipped to `size`, then zeros over the rest of `[offset, offset + size)`. */
  def writePadded(offset: Int, size: Int, src: ByteString, from: Int, len: Int): Unit =
    if size > 0 then
      val data = src.slice(from, from + math.min(len, size))
      m.write(offset, data ++ ByteString(new Array[Byte](size - data.length)))

  def storeWord(offset: Int, word: UInt256): Unit = m.storeWord(offset, word)

  def storeByte(offset: Int, b: Byte): Unit = m.storeByte(offset, b)

  /** MLOAD: the word at `offset`; `size` grows to cover it. */
  def loadWord(offset: Int): UInt256 = m.loadWord(offset)

  /** An owned copy of the region; `size` unchanged. */
  def copyOut(offset: Int, n: Int): ByteString = m.copyOut(offset, n)

  /** A read-only view of the region; `size` unchanged. */
  def view(offset: Int, n: Int): ByteString = m.view(offset, n)

  /** Keccak-256 of the region, the zero tail streamed; `size` unchanged. */
  def hashRegion(offset: Int, n: Int): Array[Byte] =
    val (prefix, zeroTail) = m.zeroPadded(offset, n)
    kec256ZeroPadded(prefix.toArray, zeroTail)

  def expand(end: Int): Unit = m.expand(end)

  /** MCOPY: memmove; `size` covers both regions. n = 0 changes nothing. */
  def move(dst: Int, src: Int, n: Int): Unit =
    if n > 0 then
      val data = m.copyOut(src, n)
      m.expand(src + n)
      m.write(dst, data)

  /** An independent memory with the same content. */
  def snapshot(): Memory = m.snapshot()

  /** (written, capacity) of the buffer, for the heap check (T089, B7). */
  def heap: Option[(Int, Int)] = Some((m.writtenLength, m.capacity))

object SubjectMemory:
  def empty: SubjectMemory = new SubjectMemory(Memory.empty)
