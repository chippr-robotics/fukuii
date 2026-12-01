package com.chipprbots.ethereum.domain

/** Spec 021 GT-2 (data-model §9, research R-12): a base-2^64 model of Knuth's Algorithm D (TAOCP vol. 2, 4.3.1), in the
  * shape of Hacker's Delight's `divmnu`, on `BigInt` digits. Test tree only.
  *
  * It exists to construct and check the rows that force Algorithm D's rare steps (L07, L08, L12): it reports, digit by
  * digit, how many times D3 corrected q̂, whether D3 stopped because r̂ reached 2^64 (the test `q̂·v[n−2] > b·r̂ +
  * u[j+n−2]` is then false by construction, and a 64-bit r̂ would wrap), and whether D6 added back. The model divides
  * exactly; it asserts its own quotient and remainder against `BigInt` `/` and `%`.
  *
  * The real kernels (`UInt256Kernels`, S1) are checked against these rows by GT-2 and by T039's scoverage report.
  */
// scalastyle:off magic.number
object DivmnuModel:

  private val B: BigInt = BigInt(1) << 64
  private val DigitMask: BigInt = B - 1

  /** What one quotient digit's step did.
    *
    * @param corrections
    *   how many times D3 decremented q̂
    * @param rhatOverflow
    *   D3 stopped because r̂ reached 2^64 after a correction
    * @param addBack
    *   D6 ran
    */
  final case class Step(corrections: Int, rhatOverflow: Boolean, addBack: Boolean)

  /** The quotient, the remainder, the normalisation shift (D1) and one [[Step]] per quotient digit, high digit first.
    * `steps` is empty when the long-division loop does not run (a one-digit divisor, or a dividend shorter than it).
    */
  final case class Trace(q: BigInt, r: BigInt, shift: Int, steps: Seq[Step]):
    /** D3 corrected once and stopped at r̂ ≥ 2^64 (L12). */
    def overflowAfterFirstCorrection: Boolean = steps.exists(s => s.corrections == 1 && s.rhatOverflow)

    /** D3 corrected twice (L08). */
    def doubleCorrection: Boolean = steps.exists(_.corrections >= 2)

    /** D6 added back (L07). */
    def addBack: Boolean = steps.exists(_.addBack)

  /** Little-endian base-2^64 digits of `x >= 0`, without leading zero digits (at least one digit). */
  def digits(x: BigInt): Vector[BigInt] =
    require(x.signum >= 0)
    if x == 0 then Vector(BigInt(0))
    else Iterator.iterate(x)(_ >> 64).takeWhile(_ > 0).map(_ & DigitMask).toVector

  private def padded(x: BigInt, length: Int): Array[BigInt] =
    val d = digits(x)
    Array.tabulate(length)(i => if i < d.length then d(i) else BigInt(0))

  /** `u / v` and `u % v` by Algorithm D, for `u >= 0` and `v > 0`. */
  def divmnu(u: BigInt, v: BigInt): Trace =
    require(u.signum >= 0 && v.signum > 0)
    val n = digits(v).length
    val m = digits(u).length
    if n == 1 || m < n then Trace(u / v, u % v, 0, Seq.empty)
    else
      val shift = 64 - digits(v).last.bitLength // D1: the divisor's top digit gets its top bit set
      val vn = padded(v << shift, n)
      val un = padded(u << shift, m + 1)
      val vNorm = v << shift
      val steps = Seq.newBuilder[Step]
      var q = BigInt(0)
      for j <- (m - n) to 0 by -1 do
        // D3: estimate q̂ from the top two digits, and correct it at most twice.
        val top = un(j + n) * B + un(j + n - 1)
        var qhat = top / vn(n - 1)
        var rhat = top - qhat * vn(n - 1)
        var corrections = 0
        var overflow = false
        while !overflow && (qhat >= B || qhat * vn(n - 2) > B * rhat + un(j + n - 2)) do
          qhat -= 1
          rhat += vn(n - 1)
          corrections += 1
          if rhat >= B then overflow = true
        // D4: multiply and subtract; D5, D6: add back if the window went negative.
        val window = (0 to n).foldLeft(BigInt(0))((acc, i) => acc + (un(j + i) << (64 * i)))
        var t = window - qhat * vNorm
        val addBack = t.signum < 0
        if addBack then
          qhat -= 1
          t += vNorm
        for i <- 0 to n do un(j + i) = (t >> (64 * i)) & DigitMask
        q += qhat << (64 * j)
        steps += Step(corrections, overflow, addBack)
      // D8: unnormalise the remainder.
      val r = (0 until n).foldLeft(BigInt(0))((acc, i) => acc + (un(i) << (64 * i))) >> shift
      require(q == u / v && r == u % v, s"DivmnuModel: wrong result for $u / $v")
      Trace(q, r, shift, steps.result())
