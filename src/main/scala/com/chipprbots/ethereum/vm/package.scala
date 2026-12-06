package com.chipprbots.ethereum

import com.chipprbots.ethereum.domain.UInt256

package object vm:

  /** Number of 32-byte UInt256s required to hold n bytes (~= math.ceil(n / 32))
    */
  def wordsForBytes(n: BigInt): BigInt =
    if n == 0 then 0 else (n - 1) / UInt256.Size + 1

  /** [[wordsForBytes]] of a word, unbounded (spec 021 S2, forge C11). Below 2^63 (w1 = w2 = w3 = 0 and w0 >= 0) it is
    * computed in a `Long`, as `(n - 1) / 32 + 1`, which cannot overflow there, where a signed `(n + 31) / 32` overflows
    * at `2^63 - 1`. Every larger word takes the `BigInt` form (F02 pins 2^63 - 1, 2^63, 2^64, 2^256 - 1).
    */
  def wordsForBytes(n: UInt256): BigInt =
    if (n.w1 | n.w2 | n.w3) == 0L && n.w0 >= 0L then wordsForBytes(n.w0)
    else wordsForBytes(n.toBigInt)

  /** [[wordsForBytes]] of a byte count. It exists so that an `Int` size (code, input, memory) resolves here by
    * widening, never to the word overload through `int2UInt256` (spec 021 C11). A negative count, which no caller has,
    * takes the `BigInt` form, as before.
    */
  def wordsForBytes(n: Long): BigInt =
    if n == 0L then 0
    else if n > 0L then (n - 1) / UInt256.Size + 1
    else wordsForBytes(BigInt(n))
