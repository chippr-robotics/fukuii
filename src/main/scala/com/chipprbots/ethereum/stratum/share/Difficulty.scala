package com.chipprbots.ethereum.stratum.share

import org.apache.pekko.util.ByteString

/** Share difficulty units (spec 031 research R-08): the one place the stratum service turns a difficulty into a target
  * and back.
  *
  * A difficulty `d` is an integer count of expected hashes, the unit of block difficulty, and its target is ⌊2²⁵⁶ / d⌋:
  * a result meets it where `result ≤ target` (core-geth `verifySeal`, `EthashUtils.checkDifficulty`). A share target
  * and a network target therefore compare directly.
  *
  * '''d = 1.''' ⌊2²⁵⁶ / 1⌋ = 2²⁵⁶ needs 33 bytes. `EthMiningService.workTarget` keeps core-geth's `BytesToHash` crop
  * for `eth_getWork`, which turns it into 32 zero bytes, a target no result meets. Here the target is capped at 2²⁵⁶ −
  * 1, which every 32-byte result meets, as it meets 2²⁵⁶: the same judgement, and a target that fits the wire.
  *
  * '''EthereumStratum/1.0.0 units.''' NiceHash's `mining.set_difficulty` sends `D = diff1Target / shareTarget` as a
  * double, with `diff1Target = 0x00000000ffff` and 52 zero hex digits; one unit is about 2³² hashes. A share is always
  * judged against the integer target the node derived, never against a double read back.
  */
object Difficulty:

  /** 2²⁵⁶. */
  val Two256: BigInt = BigInt(1) << 256

  /** The easiest target a 32-byte field holds, and the target of difficulty 1. */
  val MaxTarget: BigInt = Two256 - 1

  /** NiceHash's `diff1Target`: `0x00000000ffff` followed by 52 zero hex digits. */
  val Diff1Target: BigInt = BigInt("00000000ffff" + "0" * 52, 16)

  /** The target of difficulty `d` (at least 1): ⌊2²⁵⁶ / d⌋, capped at 2²⁵⁶ − 1. */
  def target(d: BigInt): BigInt =
    require(d >= 1, s"a difficulty is at least 1, was $d")
    (Two256 / d).min(MaxTarget)

  /** [[target]] as the 32 big-endian bytes the wire carries. */
  def targetBytes(d: BigInt): ByteString = toBytes32(target(d))

  /** The difficulty of `target` (1 to 2²⁵⁶ − 1): ⌊2²⁵⁶ / target⌋, the largest `d` whose target is not below it, so
    * `target(difficultyOf(target(d))) == target(d)` for every d, and `difficultyOf(target(d)) == d` for d ≤ 2¹²⁸.
    */
  def difficultyOf(t: BigInt): BigInt =
    require(t >= 1 && t <= MaxTarget, s"a target is within 1 and 2^256 - 1, was $t")
    Two256 / t

  /** The result of a hashimoto (32 big-endian bytes) as an integer, to compare with a target. */
  def resultOf(bytes: ByteString): BigInt = BigInt(1, bytes.toArray)

  /** Whether `result` meets the target of difficulty `d`: `result ≤ ⌊2²⁵⁶ / d⌋`. */
  def meets(result: BigInt, d: BigInt): Boolean = result <= target(d)

  /** NiceHash's difficulty of `target`: `diff1Target / target`, as `mining.set_difficulty` sends it. */
  def es1Of(t: BigInt): Double =
    require(t >= 1, s"a target is at least 1, was $t")
    (BigDecimal(Diff1Target) / BigDecimal(t)).toDouble

  /** The integer target of NiceHash difficulty `es1` (above 0): the exact quotient `diff1Target / es1`, rounded down,
    * so the node's target is never easier than the one the double stands for (R-08: rounding is conservative).
    */
  def targetOfEs1(es1: Double): BigInt =
    require(es1 > 0 && !es1.isInfinite && !es1.isNaN, s"a NiceHash difficulty is above 0, was $es1")
    val exact = BigDecimal(Diff1Target, Exact) / new BigDecimal(new java.math.BigDecimal(es1), Exact)
    exact.setScale(0, BigDecimal.RoundingMode.FLOOR).toBigInt.max(1).min(MaxTarget)

  /** The NiceHash difficulty `mining.set_difficulty` sends for a job sent at difficulty `d` (spec 031 S5): the smallest
    * double `D` whose target ([[targetOfEs1]], the exact quotient floored) is not easier than [[target]]`(d)`, the
    * target the node judges the job's shares against. So every share a miner finds at the target it derives from `D`
    * meets the node's, and the two differ by less than one unit of the double's last place.
    *
    * [[es1Of]] rounds to the nearest double, which may be below the exact quotient and give the miner a target easier
    * than the node's; `D` is raised a unit of the last place at a time until it is not (once at most, in practice).
    */
  def es1Wire(d: BigInt): Double =
    val t = target(d)
    var es1 = es1Of(t)
    while targetOfEs1(es1) > t do es1 = Math.nextUp(es1)
    es1

  /** The difficulty in expected hashes of NiceHash difficulty `es1` (above 0): that of its target, [[targetOfEs1]]. An
    * authorize password's `d=` is read with it (spec 031 S5).
    */
  def fromEs1(es1: Double): BigInt = difficultyOf(targetOfEs1(es1))

  // enough digits for any 256-bit quotient to come out exact before it is floored
  private val Exact = new java.math.MathContext(200)

  private def toBytes32(n: BigInt): ByteString =
    val raw = n.toByteArray.dropWhile(_ == 0)
    ByteString(Array.fill[Byte](32 - raw.length)(0) ++ raw)
