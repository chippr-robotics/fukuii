package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.kec256ZeroPadded
import com.chipprbots.ethereum.domain.UInt256

/** Spec 021 S4 (T083): the memory under test, driven through S4's API (contracts/memory.md §2), whatever `Memory` is.
  *
  * The memory differential and the M rows call only this class, so the slice's commits migrate the memory construction
  * here, once, and never the generators, the oracle or an expected value (as PinHarness does for the opcode pins).
  *
  * '''On S3's tip''' (this commit) `Memory` is immutable, so each operation threads the new value through `m`, with the
  * S4 semantics written out on the old API: a region read (`copyOut`, `view`, `hashRegion`) never changes `size`, and
  * only `loadWord` and `expand` move it without writing. `heap` is `None`: the immutable class has no buffer, so T089's
  * heap check is red here by design.
  */
final class SubjectMemory private (private var m: Memory):

  def memory: Memory = m

  def size: Int = m.size

  def write(offset: Int, src: ByteString): Unit = m = m.store(UInt256(offset), src)

  /** `src[from, from + len)` clipped to `size`, then zeros over the rest of `[offset, offset + size)`. */
  def writePadded(offset: Int, size: Int, src: ByteString, from: Int, len: Int): Unit =
    if size > 0 then
      val data = src.slice(from, from + math.min(len, size))
      m = m.store(UInt256(offset), data ++ ByteString(new Array[Byte](size - data.length)))

  def storeWord(offset: Int, word: UInt256): Unit = m = m.store(UInt256(offset), word)

  def storeByte(offset: Int, b: Byte): Unit = m = m.store(UInt256(offset), b)

  /** MLOAD: the word at `offset`; `size` grows to cover it. */
  def loadWord(offset: Int): UInt256 =
    val (w, m1) = m.load(UInt256(offset))
    m = m1
    w

  /** An owned copy of the region; `size` unchanged. */
  def copyOut(offset: Int, n: Int): ByteString = m.load(UInt256(offset), UInt256(n))._1

  /** A read-only view of the region; `size` unchanged. */
  def view(offset: Int, n: Int): ByteString = m.load(UInt256(offset), UInt256(n))._1

  /** Keccak-256 of the region, the zero tail streamed; `size` unchanged. */
  def hashRegion(offset: Int, n: Int): Array[Byte] =
    val (prefix, zeroTail, _) = m.loadZeroPadded(UInt256(offset), UInt256(n))
    kec256ZeroPadded(prefix.toArray, zeroTail)

  def expand(end: Int): Unit = m = m.expand(UInt256.Zero, UInt256(end))

  /** MCOPY: memmove; `size` covers both regions. n = 0 changes nothing. */
  def move(dst: Int, src: Int, n: Int): Unit =
    if n > 0 then
      val (data, m1) = m.load(UInt256(src), UInt256(n))
      m = m1.store(UInt256(dst), data)

  /** An independent memory with the same content. */
  def snapshot(): Memory = m

  /** (written, capacity) of the buffer, for the heap check (T089, B7): none on the immutable class. */
  def heap: Option[(Int, Int)] = None

object SubjectMemory:
  def empty: SubjectMemory = new SubjectMemory(Memory.empty)
