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

  /** `st` with a snapshot of its stack and of its memory: the pre-step state a spec compares `execute`'s result with.
    * `execute` changes the frame's stack and memory in place, and every copy of a state shares both, so a state kept
    * without this would compare a stack or a memory with itself (S4 review, mithril M2).
    */
  def frozen[W <: WorldStateProxy[W, S], S <: Storage[S]](st: ProgramState[W, S]): ProgramState[W, S] =
    st.withStack(st.stack.snapshot()).withMemory(st.memory.snapshot())

  /** A memory holding `bytes` from offset 0. */
  def memoryOf(bytes: ByteString): Memory =
    val m = Memory.empty
    m.write(0, bytes)
    m

  /** A word that must be an exact `Int` offset or size: the immutable class's `toInt` would silently keep its low 31
    * bits, and a test that passed a wider word would then build a memory no opcode could reach (S4 review, M6).
    */
  private def exact(what: String, w: UInt256): Int =
    require(w.isValidInt, s"$what ${w.toHexString} is not an Int: a test memory takes exact offsets and sizes")
    w.toInt

  extension (m: Memory)

    /** A copy of `m` with `data` written at `offset` (an empty `data` changes nothing). Never `m` itself. */
    def stored(offset: UInt256, data: ByteString): Memory =
      val c = m.snapshot()
      c.write(exact("offset", offset), data)
      c

    def stored(offset: UInt256, data: Array[Byte]): Memory = stored(offset, ByteString(data))

    def stored(offset: UInt256, b: Byte): Memory = stored(offset, ByteString(b))

    def stored(offset: UInt256, word: UInt256): Memory = stored(offset, word.bytes)

    /** The bytes of `[offset, offset + size)`, and a copy of `m` expanded to cover them (a plain copy for size 0, when
      * the offset may be any word). Never `m` itself, so a later change to `m` cannot show in the result.
      */
    def loaded(offset: UInt256, size: UInt256): (ByteString, Memory) =
      val n = exact("size", size)
      if n == 0 then (ByteString.empty, m.snapshot())
      else (m.copyOut(exact("offset", offset), n), expanded(offset, size))

    /** The word at `offset`, and a copy of `m` expanded to cover it. */
    def loadedWord(offset: UInt256): (UInt256, Memory) =
      val (bytes, after) = loaded(offset, UInt256(UInt256.Size))
      (UInt256(bytes), after)

    /** A copy of `m` with `size` covering `[offset, offset + size)` (unchanged in content for size 0, or when it
      * already covers it). Never `m` itself.
      */
    def expanded(offset: UInt256, size: UInt256): Memory =
      val c = m.snapshot()
      if exact("size", size) > 0 then c.expand(exact("end", offset + size))
      c
