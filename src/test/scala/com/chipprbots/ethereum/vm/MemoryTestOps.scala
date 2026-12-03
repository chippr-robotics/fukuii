package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.UInt256

/** Spec 021 S4 (T094, T095): the immutable memory's operations, for tests that compute an expected memory.
  *
  * `Memory` is a mutable per-frame buffer from S4 and has no `UInt256`-typed API. A test that needs "this memory with
  * that store applied" or "the bytes and the expanded memory" takes them here: each operation works on a `snapshot()`
  * and never changes the memory it is called on, as the immutable class's methods did. The names differ from the old
  * ones on purpose, so a call site shows that it builds a separate memory.
  */
object MemoryTestOps:

  /** A memory holding `bytes` from offset 0. */
  def memoryOf(bytes: ByteString): Memory =
    val m = Memory.empty
    m.write(0, bytes)
    m

  extension (m: Memory)

    /** A copy of `m` with `data` written at `offset` (an empty `data` changes nothing). */
    def stored(offset: UInt256, data: ByteString): Memory =
      val c = m.snapshot()
      c.write(offset.toInt, data)
      c

    def stored(offset: UInt256, data: Array[Byte]): Memory = stored(offset, ByteString(data))

    def stored(offset: UInt256, b: Byte): Memory = stored(offset, ByteString(b))

    def stored(offset: UInt256, word: UInt256): Memory = stored(offset, word.bytes)

    /** The bytes of `[offset, offset + size)`, and a copy of `m` expanded to cover them (unchanged for size 0). */
    def loaded(offset: UInt256, size: UInt256): (ByteString, Memory) =
      val n = size.toInt
      if n <= 0 then (ByteString.empty, m)
      else (m.copyOut(offset.toInt, n), expanded(offset, size))

    /** The word at `offset`, and a copy of `m` expanded to cover it. */
    def loadedWord(offset: UInt256): (UInt256, Memory) =
      val (bytes, after) = loaded(offset, UInt256(UInt256.Size))
      (UInt256(bytes), after)

    /** A copy of `m` with `size` covering `[offset, offset + size)`, or `m` itself if it already does or size is 0. */
    def expanded(offset: UInt256, size: UInt256): Memory =
      val end = (offset + size).toInt
      if size.isZero || m.size >= end then m
      else
        val c = m.snapshot()
        c.expand(end)
        c
