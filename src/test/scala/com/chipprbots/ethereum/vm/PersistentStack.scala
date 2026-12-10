package com.chipprbots.ethereum.vm

import com.chipprbots.ethereum.domain.UInt256

/** Spec 021 S3 (T073): the List-backed stack's persistent operations, for tests that compute an expected stack from an
  * input one. Each works on a `snapshot()` and leaves the receiver as it was, with exactly the old semantics: lenient
  * out of range (`Zero` words, the stack unchanged), all or nothing for `pushed(Seq)`.
  *
  * Only for expectations. Code under test mutates the live stack; a test that executes an instruction and then reads
  * the input state's stack runs it on `state.withStack(state.stack.snapshot())` first (snapshot-before-execute).
  */
object PersistentStack:
  extension (s: Stack)
    /** The top word and the stack without it. */
    def popped(): (UInt256, Stack) =
      val c = s.snapshot()
      val w = c.pop()
      (w, c)

    /** The top `n` words, top first, and the stack without them; `n` zeros and the stack unchanged if `n > size`. */
    def popped(n: Int): (Seq[UInt256], Stack) =
      if n >= 0 && n <= s.size then
        val c = s.snapshot()
        c.drop(n)
        (s.toSeq.take(n), c)
      else (Seq.fill(n)(UInt256.Zero), s.snapshot())

    def pushed(word: UInt256): Stack =
      val c = s.snapshot()
      c.push(word)
      c

    /** `words` pushed, the last on top; unchanged if they do not all fit. */
    def pushed(words: Seq[UInt256]): Stack =
      val c = s.snapshot()
      c.push(words)
      c

    def dupped(i: Int): Stack =
      val c = s.snapshot()
      c.dup(i)
      c

    def swapped(i: Int): Stack =
      val c = s.snapshot()
      c.swap(i)
      c
