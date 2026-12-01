package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import scala.annotation.compileTimeOnly
import scala.language.implicitConversions

// scalastyle:off number.of.methods
// scalastyle:off magic.number
object UInt256:

  /** Size of UInt256 byte representation */
  val Size: Int = 32

  val MaxValue: UInt256 = new UInt256(-1L, -1L, -1L, -1L)

  val Zero: UInt256 = new UInt256(0L, 0L, 0L, 0L)

  val One: UInt256 = new UInt256(1L, 0L, 0L, 0L)

  val Two: UInt256 = new UInt256(2L, 0L, 0L, 0L)

  /** The word with little-endian limbs (w0, w1, w2, w3), for the word stack and the kernels (contract §3). */
  private[ethereum] def fromLimbs(w0: Long, w1: Long, w2: Long, w3: Long): UInt256 = new UInt256(w0, w1, w2, w3)

  /** D3: a word holds at most 32 bytes. Explicit and non-inline, so that `apply` carries no closure (R-6, R-16); the
    * type and message are what `require` threw before spec 021.
    */
  private def tooLong(n: Int): Nothing =
    throw new IllegalArgumentException(
      "requirement failed: Input byte array cannot be longer than " + Size + ": " + n
    )

  /** Big-endian, right-aligned; empty gives `Zero`; more than 32 bytes, even leading zeros, throws (D3, C04, P04). */
  def apply(bytes: ByteString): UInt256 =
    val len = bytes.length
    if len > Size then tooLong(len)
    var w0 = 0L
    var w1 = 0L
    var w2 = 0L
    var w3 = 0L
    var i = 0
    while i < len do
      val j = len - 1 - i // the byte's significance, 0 = least significant
      val b = (bytes(i) & 0xff).toLong << ((j & 7) << 3)
      (j >>> 3) match
        case 0 => w0 |= b
        case 1 => w1 |= b
        case 2 => w2 |= b
        case _ => w3 |= b
      i += 1
    new UInt256(w0, w1, w2, w3)

  /** As `apply(ByteString)`, read from the array without copying it. */
  def apply(array: Array[Byte]): UInt256 =
    val len = array.length
    if len > Size then tooLong(len)
    var w0 = 0L
    var w1 = 0L
    var w2 = 0L
    var w3 = 0L
    var i = 0
    while i < len do
      val j = len - 1 - i
      val b = (array(i) & 0xff).toLong << ((j & 7) << 3)
      (j >>> 3) match
        case 0 => w0 |= b
        case 1 => w1 |= b
        case 2 => w2 |= b
        case _ => w3 |= b
      i += 1
    new UInt256(w0, w1, w2, w3)

  // DC-3 allow: apply(BigInt)
  /** n mod 2^256 for every integer, negative or ≥ 2^256 (C05, P03): limb k is the low 64 bits of the two's-complement
    * form of n >> 64k (`shiftRight` is arithmetic). A value that fits a `Long` sign-extends, as `apply(Long)` does.
    */
  def apply(n: BigInt): UInt256 =
    if n.isValidLong then apply(n.longValue)
    else
      val b = n.bigInteger
      new UInt256(b.longValue, b.shiftRight(64).longValue, b.shiftRight(128).longValue, b.shiftRight(192).longValue)
  // DC-3 end

  def apply(b: Boolean): UInt256 =
    if b then One else Zero

  /** Sign-extending: −1L gives `MaxValue` (C06, P01). */
  def apply(n: Long): UInt256 =
    val s = n >> 63
    new UInt256(n, s, s, s)

  // DC-3 allow: toUInt256
  extension (bigInt: BigInt) def toUInt256: UInt256 = UInt256(bigInt)
  // DC-3 end

  // DC-3 allow: uint256ToBigInt
  implicit def uint256ToBigInt(uint: UInt256): BigInt = uint.toBigInt
  // DC-3 end

  implicit def byte2UInt256(b: Byte): UInt256 = UInt256(b)

  implicit def int2UInt256(i: Int): UInt256 = UInt256(i)

  implicit def long2UInt256(l: Long): UInt256 = UInt256(l)

  implicit def bool2UInt256(b: Boolean): UInt256 = UInt256(b)

  /** The lowercase hex digits, for `toHexQuantity`. */
  private[domain] val HexDigits: String = "0123456789abcdef"

  // DC-3 allow: toSign
  /** 2^256, for `toSign` only; it goes with `toSign` at T054 (R-15). */
  private val Modulus: BigInt = BigInt(2).pow(256)
  // DC-3 end

/** Represents 256 bit unsigned integers with standard arithmetic, byte-wise operation and EVM-specific extensions.
  *
  * Spec 021: four little-endian `Long` limbs, value = u(w0) + u(w1)·2^64 + u(w2)·2^128 + u(w3)·2^192, each limb read
  * unsigned; bit 255 (the top bit of w3) is the EVM sign bit. Every 4-tuple is a valid value, so there is no
  * constructor check. The arithmetic is in [[UInt256Kernels]], written once for this type and the word stack
  * (data-model §1, §2). Immutable, with no lazy or cached field (R-16): `bytes` and `toBigInt` are built per call.
  */
final class UInt256 private[domain] (
    private[ethereum] val w0: Long,
    private[ethereum] val w1: Long,
    private[ethereum] val w2: Long,
    private[ethereum] val w3: Long
) extends Ordered[UInt256]:

  import UInt256.*

  // byte-wise operations

  /** 32 bytes, big-endian, from w3 down to w0 (C07, P06), built per call. The array is never retained, so it is wrapped
    * without a copy.
    */
  def bytes: ByteString = ByteString.fromArrayUnsafe(toByteArray)

  /** The 32-byte big-endian form, in a new array. */
  private def toByteArray: Array[Byte] =
    val a = new Array[Byte](Size)
    var i = 0
    while i < 8 do
      val sh = 56 - 8 * i
      a(i) = (w3 >>> sh).toByte
      a(8 + i) = (w2 >>> sh).toByte
      a(16 + i) = (w1 >>> sh).toByte
      a(24 + i) = (w0 >>> sh).toByte
      i += 1
    a

  /** Used for gas calculation for EXP opcode. See YP Appendix H.1 (220) For n > 0: (n.bitLength - 1) / 8 + 1 == 1 +
    * floor(log_256(n))
    *
    * @return
    *   Size in bytes excluding the leading 0 bytes
    */
  def byteSize: Int =
    if isZero then 0 else (256 - UInt256Kernels.numberOfLeadingZeros(w0, w1, w2, w3) + 7) / 8

  /** The number of zero bits above the most significant set bit: 256 for zero (CLZ, EIP-7939; E31, L02). */
  def numberOfLeadingZeros: Int = UInt256Kernels.numberOfLeadingZeros(w0, w1, w2, w3)

  /** BYTE: byte `that` counted from the most significant; `Zero` for an index of 32 or more, of any size (E25). */
  def getByte(that: UInt256): UInt256 =
    if UInt256Kernels.isAtLeast(that.w0, that.w1, that.w2, that.w3, 32L) then Zero
    else UInt256Kernels.byte(w0, w1, w2, w3, that.w0.toInt)(new UInt256(_, _, _, _))

  // standard arithmetic

  def &(that: UInt256): UInt256 =
    UInt256Kernels.and(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)(new UInt256(_, _, _, _))

  def |(that: UInt256): UInt256 =
    UInt256Kernels.or(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)(new UInt256(_, _, _, _))

  def ^(that: UInt256): UInt256 =
    UInt256Kernels.xor(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)(new UInt256(_, _, _, _))

  def unary_- : UInt256 = UInt256Kernels.neg(w0, w1, w2, w3)(new UInt256(_, _, _, _))

  def unary_~ : UInt256 = UInt256Kernels.not(w0, w1, w2, w3)(new UInt256(_, _, _, _))

  def +(that: UInt256): UInt256 =
    UInt256Kernels.add(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)(new UInt256(_, _, _, _))

  def -(that: UInt256): UInt256 =
    UInt256Kernels.sub(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)(new UInt256(_, _, _, _))

  def *(that: UInt256): UInt256 =
    UInt256Kernels.mul(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)(new UInt256(_, _, _, _))

  /** this^that mod 2^256; 0^0 = 1 (E19–E21). */
  def **(that: UInt256): UInt256 =
    val s = new Array[Long](UInt256Kernels.ScratchLimbs)
    UInt256Kernels.exp(s, w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)
    val acc = UInt256Kernels.ExpAcc
    new UInt256(s(acc), s(acc + 1), s(acc + 2), s(acc + 3))

  /** Unsigned (E32, P12, L05). */
  def compare(that: UInt256): Int = UInt256Kernels.compareU(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)

  def min(that: UInt256): UInt256 = if compare(that) < 0 then this else that

  def max(that: UInt256): UInt256 = if compare(that) > 0 then this else that

  def isZero: Boolean = UInt256Kernels.isZero(w0, w1, w2, w3)

  /** Bit 255, the EVM sign bit: the word is negative in two's complement (data-model §1.3; E28). */
  def isNegative: Boolean = w3 < 0L

  /** The value is below 2^31, so `toInt` is exact (data-model §1.4; O04, O05). Every limb is tested: a word whose low
    * 31 bits are small but has any higher bit set is not a valid `Int`.
    */
  def isValidInt: Boolean = (w1 | w2 | w3) == 0L && (w0 >>> 31) == 0L

  /** EIP-145's "the shift is 256 or more", for this word as a shift amount: the one predicate the shift members and the
    * SHL, SHR and SAR opcodes share (data-model §1.4).
    */
  private[ethereum] def isWideShift: Boolean = UInt256Kernels.isWideShift(w0, w1, w2, w3)

  /** Logical shift left with EVM semantics for every shift: 256 or more gives `Zero` (D2; E26, L01, L10). */
  def <<(that: UInt256): UInt256 =
    if that.isWideShift then Zero else UInt256Kernels.shl(w0, w1, w2, w3, that.w0.toInt)(new UInt256(_, _, _, _))

  /** Logical shift right with EVM semantics for every shift: 256 or more gives `Zero` (D2; E27, L01, L10). */
  def >>(that: UInt256): UInt256 =
    if that.isWideShift then Zero else UInt256Kernels.shr(w0, w1, w2, w3, that.w0.toInt)(new UInt256(_, _, _, _))

  // EVM-specific arithmetic

  /** Retired (spec 021 D1, P15): use [[div]]. Kept as a compile-time error so a leftover `a / b` on two words cannot
    * resolve through the implicit conversion to `BigInt./`, which neither wraps mod 2^256 nor gives `Zero` on a zero
    * divisor.
    */
  // $COVERAGE-OFF$ unreachable: any call is a compile error (T039)
  @compileTimeOnly("UInt256./ is retired (spec 021 D1): use div, which gives Zero on a zero divisor")
  def /(that: UInt256): UInt256 = div(that)
  // $COVERAGE-ON$

  /** DIV: divisor zero gives `Zero` (E04, E05, E11, L07–L09, L12). */
  def div(that: UInt256): UInt256 =
    if that.isZero then Zero
    else
      val s = new Array[Long](UInt256Kernels.ScratchLimbs)
      UInt256Kernels.divmod(s, w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3, storeQ = true)
      val q = UInt256Kernels.Qt
      new UInt256(s(q), s(q + 1), s(q + 2), s(q + 3))

  /** SDIV: divisor zero gives `Zero`; |a| / |b| unsigned, negated iff the signs differ, so it truncates toward zero.
    * (−2^255) / (−1) = −2^255 needs no special case (E07–E10b).
    */
  def sdiv(that: UInt256): UInt256 =
    if that.isZero then Zero
    else
      val s = new Array[Long](UInt256Kernels.ScratchLimbs)
      val negA = w3 < 0L
      val negB = that.w3 < 0L
      val un = UInt256Kernels.Un
      val vn = UInt256Kernels.Vn
      if negA then UInt256Kernels.setNeg(s, un, w0, w1, w2, w3)
      else UInt256Kernels.setDividend(s, w0, w1, w2, w3)
      if negB then UInt256Kernels.setNeg(s, vn, that.w0, that.w1, that.w2, that.w3)
      else UInt256Kernels.setDivisor(s, that.w0, that.w1, that.w2, that.w3)
      UInt256Kernels.udivrem(s, un, 4, storeQ = true)
      val q = UInt256Kernels.Qt
      if negA != negB then UInt256Kernels.neg(s(q), s(q + 1), s(q + 2), s(q + 3))(new UInt256(_, _, _, _))
      else new UInt256(s(q), s(q + 1), s(q + 2), s(q + 3))

  /** MOD: divisor zero gives `Zero`; remainder-only. */
  def mod(that: UInt256): UInt256 =
    if that.isZero then Zero
    else
      val s = new Array[Long](UInt256Kernels.ScratchLimbs)
      UInt256Kernels.divmod(s, w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3, storeQ = false)
      val r = UInt256Kernels.Un
      new UInt256(s(r), s(r + 1), s(r + 2), s(r + 3))

  /** SMOD: divisor zero gives `Zero`; |a| mod |b| unsigned, negated iff the dividend is negative (E12, E13). */
  def smod(that: UInt256): UInt256 =
    if that.isZero then Zero
    else
      val s = new Array[Long](UInt256Kernels.ScratchLimbs)
      val negA = w3 < 0L
      val un = UInt256Kernels.Un
      val vn = UInt256Kernels.Vn
      if negA then UInt256Kernels.setNeg(s, un, w0, w1, w2, w3)
      else UInt256Kernels.setDividend(s, w0, w1, w2, w3)
      if that.w3 < 0L then UInt256Kernels.setNeg(s, vn, that.w0, that.w1, that.w2, that.w3)
      else UInt256Kernels.setDivisor(s, that.w0, that.w1, that.w2, that.w3)
      UInt256Kernels.udivrem(s, un, 4, storeQ = false)
      if negA then UInt256Kernels.neg(s(un), s(un + 1), s(un + 2), s(un + 3))(new UInt256(_, _, _, _))
      else new UInt256(s(un), s(un + 1), s(un + 2), s(un + 3))

  /** ADDMOD: (this + that) mod modulus, with no wrap first; modulus zero gives `Zero` (E14–E16, L11). */
  def addmod(that: UInt256, modulus: UInt256): UInt256 =
    if modulus.isZero then Zero
    else
      val s = new Array[Long](UInt256Kernels.ScratchLimbs)
      UInt256Kernels.addmod(
        s,
        w0,
        w1,
        w2,
        w3,
        that.w0,
        that.w1,
        that.w2,
        that.w3,
        modulus.w0,
        modulus.w1,
        modulus.w2,
        modulus.w3
      )
      val r = UInt256Kernels.Un
      new UInt256(s(r), s(r + 1), s(r + 2), s(r + 3))

  /** MULMOD: (this · that) mod modulus over the full 512-bit product; modulus zero gives `Zero` (E17, E18). */
  def mulmod(that: UInt256, modulus: UInt256): UInt256 =
    if modulus.isZero then Zero
    else
      val s = new Array[Long](UInt256Kernels.ScratchLimbs)
      UInt256Kernels.mulmod(
        s,
        w0,
        w1,
        w2,
        w3,
        that.w0,
        that.w1,
        that.w2,
        that.w3,
        modulus.w0,
        modulus.w1,
        modulus.w2,
        modulus.w3
      )
      val r = UInt256Kernels.Un
      new UInt256(s(r), s(r + 1), s(r + 2), s(r + 3))

  /** Two's-complement less-than (E33, L06). */
  def slt(that: UInt256): Boolean = UInt256Kernels.slt(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)

  /** Two's-complement greater-than (E33, L06). */
  def sgt(that: UInt256): Boolean = UInt256Kernels.sgt(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)

  /** Arithmetic shift right (EVM SAR) for every shift: 256 or more gives the sign fill (D2; E28, L01, L10). */
  def sshift(that: UInt256): UInt256 =
    if that.isWideShift then (if w3 < 0L then MaxValue else Zero)
    else UInt256Kernels.sar(w0, w1, w2, w3, that.w0.toInt)(new UInt256(_, _, _, _))

  /** SIGNEXTEND: an index of 31 or more leaves the word unchanged; index 31 is the identity by construction (E23, E24).
    */
  def signExtend(that: UInt256): UInt256 =
    if UInt256Kernels.isAtLeast(that.w0, that.w1, that.w2, that.w3, 31L) then this
    else UInt256Kernels.signExtend(w0, w1, w2, w3, that.w0.toInt)(new UInt256(_, _, _, _))

  /** this + that, saturating at `MaxValue` (C11). */
  def fillingAdd(that: UInt256): UInt256 =
    UInt256Kernels.fillingAdd(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)(new UInt256(_, _, _, _))

  // standard methods
  override def equals(that: Any): Boolean = // §3h: FORGE-confirmed — java.lang.Object.equals signature is fixed by JVM
    that match
      case that: UInt256 => UInt256Kernels.eqLimbs(w0, w1, w2, w3, that.w0, that.w1, that.w2, that.w3)
      // DC-3 allow: equals
      case other => other == toBigInt // the cooperative branch, asymmetric, as before spec 021 (S6)
      // DC-3 end

  /** Equal to the `BigInt.hashCode` of the value (S6, P11), computed from the limbs without allocating. A value below
    * 2^63 hashes as a `Long` (itself if it fits an `Int`, else `(v ^ (v >>> 32)).toInt`); a larger one as
    * `BigInteger.hashCode`, the fold h = 31·h + m over its big-endian 32-bit magnitude words. Leading zero words fold
    * to 0, so folding all eight words is the same as skipping them.
    */
  override def hashCode: Int =
    if (w1 | w2 | w3) == 0L && w0 >= 0L then if w0 <= Int.MaxValue then w0.toInt else (w0 ^ (w0 >>> 32)).toInt
    else
      var h = (w3 >>> 32).toInt
      h = 31 * h + w3.toInt
      h = 31 * h + (w2 >>> 32).toInt
      h = 31 * h + w2.toInt
      h = 31 * h + (w1 >>> 32).toInt
      h = 31 * h + w1.toInt
      h = 31 * h + (w0 >>> 32).toInt
      31 * h + w0.toInt

  override def toString: String = toSignedDecString

  // DC-3 allow: string renderers
  def toDecString: String =
    toBigInt.toString

  def toSignedDecString: String =
    if w3 < 0L then "-" + (-this).toBigInt.toString else toBigInt.toString

  def toHexString: String =
    val hex = toBigInt.toString(16)
    // add zero if odd number of digits
    val extraZero = if hex.length % 2 == 0 then "" else "0"
    "0x" + extraZero + hex
  // DC-3 end

  /** `"0x"` and the minimal lowercase hex digits: `"0x0"` for zero (data-model §1.5; C08). Equal to
    * `"0x" + toBigInt.toString(16)`, built from the limbs: every limb below the most significant non-zero one gives
    * exactly 16 digits. The structLog stack and vmTrace's `push` render with it (S2, T053).
    */
  def toHexQuantity: String =
    if isZero then "0x0"
    else
      val digits = (256 - numberOfLeadingZeros + 3) >>> 2
      val out = new Array[Char](digits + 2)
      out(0) = '0'
      out(1) = 'x'
      var nibble = 0 // counted from the least significant
      while nibble < digits do
        val k = nibble >>> 4
        val limb = if k == 0 then w0 else if k == 1 then w1 else if k == 2 then w2 else w3
        out(digits + 1 - nibble) = HexDigits.charAt(((limb >>> ((nibble & 15) << 2)) & 0xfL).toInt)
        nibble += 1
      new String(out)

  // DC-3 allow: toSign
  /** The signed reading as a `BigInt`. Retired at T054, when SAR moves to the sign bit (R-15). */
  def toSign: BigInt = if w3 < 0L then toBigInt - Modulus else toBigInt
  // DC-3 end

  // conversions

  // DC-3 allow: toBigInt
  /** The non-negative value, from the 32-byte big-endian magnitude, never from a signed limb (P05, P18). Built per
    * call.
    */
  def toBigInt: BigInt =
    if (w1 | w2 | w3) == 0L && w0 >= 0L then BigInt(w0)
    else BigInt(new java.math.BigInteger(1, toByteArray))
  // DC-3 end

  /** @return
    *   an Int with MSB=0, thus a value in range [0, Int.MaxValue]: the low 31 bits (C01, P10)
    */
  def toInt: Int = w0.toInt & Int.MaxValue

  /** @return
    *   a Long with MSB=0, thus a value in range [0, Long.MaxValue]: the low 63 bits (C02, P10)
    */
  def toLong: Long = w0 & Long.MaxValue

  /** The low 8 bits, signed: equal to `BigInt.toByte`, which it shadows through `uint256ToBigInt` (C03, FR-009). */
  def toByte: Byte = w0.toByte
