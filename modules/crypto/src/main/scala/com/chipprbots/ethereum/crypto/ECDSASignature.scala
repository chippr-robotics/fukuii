package com.chipprbots.ethereum.crypto

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.asn1.x9.X9ECParameters
import org.bouncycastle.asn1.x9.X9IntegerConverter
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.crypto.signers.HMacDSAKCalculator
import org.bouncycastle.math.ec.ECAlgorithms
import org.bouncycastle.math.ec.ECCurve
import org.bouncycastle.math.ec.ECPoint

import com.chipprbots.ethereum.utils.ByteUtils

object ECDSASignature:

  val SLength = 32
  val RLength = 32
  val VLength = 1
  val EncodedLength: Int = RLength + SLength + VLength

  // byte value that indicates that bytes representing ECC point are in uncompressed format, and should be decoded properly
  val UncompressedIndicator: Byte = 0x04
  val CompressedEvenIndicator: Byte = 0x02
  val CompressedOddIndicator: Byte = 0x03

  // only naming convention
  // Pre EIP155 signature.v convention
  val negativePointSign: Byte = 27
  val positivePointSign: Byte = 28
  // yParity
  val negativeYParity: Byte = 0
  val positiveYParity: Byte = 1

  val allowedPointSigns: Set[Byte] = Set(negativePointSign, positivePointSign)

  def apply(r: ByteString, s: ByteString, v: Byte): ECDSASignature =
    // v must be treated as unsigned byte when converting to BigInt
    // For EIP-155 chains, v can be >= 128 (e.g., v=157 for ETC mainnet with chainId=61)
    // Byte type is signed, so 157 becomes -99. We need to convert as unsigned.
    ECDSASignature(BigInt(1, r.toArray), BigInt(1, s.toArray), BigInt(v & 0xff))

  def fromBytes(bytes65: ByteString): Option[ECDSASignature] =
    if bytes65.length == EncodedLength then
      Some(apply(bytes65.take(RLength), bytes65.drop(RLength).take(SLength), bytes65(64)))
    else None

  def sign(messageHash: ByteString, prvKey: ByteString): ECDSASignature =
    sign(messageHash.toArray, keyPairFromPrvKey(prvKey.toArray))

  /** Sign a messageHash, expected to be a Keccak256 hash of the original data. */
  def sign(messageHash: Array[Byte], keyPair: AsymmetricCipherKeyPair): ECDSASignature =
    if messageHash.size != 32 then
      throw new IllegalArgumentException(
        s"The message should be a hash, expected to be 32 bytes; got ${messageHash.size} bytes."
      )
    val signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest))
    signer.init(true, keyPair.getPrivate)
    val components = signer.generateSignature(messageHash)
    val r = BigInt(components(0))
    val s = ECDSASignature.canonicalise(BigInt(components(1)))
    val v = BigInt(
      ECDSASignature
        .calculateV(r, s, keyPair, messageHash)
        .getOrElse(throw new RuntimeException("Failed to calculate signature rec id"))
    )

    ECDSASignature(r, s, v)

  /** Check that a pointSign is within the allowed values {27, 28}
    * @param pointSign
    * @return
    */
  private def checkPointSignValidity(pointSign: Byte): Option[Byte] =
    Some(pointSign).filter(pointSign => allowedPointSigns.contains(pointSign))

  private def canonicalise(s: BigInt): BigInt =
    val halfCurveOrder: BigInt = curveParams.getN.shiftRight(1)
    if s > halfCurveOrder then BigInt(curve.getN) - s
    else s

  private def calculateV(r: BigInt, s: BigInt, key: AsymmetricCipherKeyPair, messageHash: Array[Byte]): Option[Byte] =
    // byte 0 of encoded ECC point indicates that it is uncompressed point, it is part of bouncycastle encoding
    val pubKey = key.getPublic.asInstanceOf[ECPublicKeyParameters].getQ.getEncoded(false).tail
    val recIdOpt = Seq(positivePointSign, negativePointSign).find { i =>
      recoverPubBytes(r, s, i, messageHash).exists(java.util.Arrays.equals(_, pubKey))
    }
    recIdOpt

  // B-1058: public-key recovery runs on BouncyCastle's custom secp256k1 curve (`SecP256K1Curve`: field elements are
  // eight 32-bit limbs with secp256k1's own reduction and square root, Jacobian formulas for a = 0, the GLV
  // endomorphism), not on the generic `crypto.curve` (`SECNamedCurves`, `ECCurve.Fp`: every field operation is a
  // BigInteger multiply and modular reduction). Both are the same group: p, a, b, G and n are checked equal below, at
  // class load, and the encoded result is the affine point, so it does not depend on the implementation. Only R and G
  // live on this curve, inside `recoverPubBytes`; signing, key generation and decoding elsewhere keep `crypto.curve`.
  // `SecP256K1Curve` extends `ECCurve.AbstractFp`, NOT `ECCurve.Fp`: never cast it (the cast would throw inside the Try
  // below and every recovery would quietly give None).
  private val recoveryParams: X9ECParameters = CustomNamedCurves.getByName("secp256k1")
  private val recoveryCurve: ECCurve = recoveryParams.getCurve
  private val recoveryG: ECPoint = recoveryParams.getG
  private val recoveryPrime: java.math.BigInteger = recoveryCurve.getField.getCharacteristic
  private val recoveryOrder: java.math.BigInteger = recoveryCurve.getOrder
  private val x9: X9IntegerConverter = new X9IntegerConverter
  private val compressedLength: Int = 1 + x9.getByteLength(recoveryCurve)

  // Fail loudly, at class load, if a BouncyCastle upgrade ever gave the two curves different parameters.
  require(
    recoveryPrime == curve.getCurve.getField.getCharacteristic &&
      recoveryCurve.getA.toBigInteger == curve.getCurve.getA.toBigInteger &&
      recoveryCurve.getB.toBigInteger == curve.getCurve.getB.toBigInteger &&
      recoveryOrder == curve.getN &&
      recoveryParams.getN == curve.getN &&
      recoveryCurve.getCofactor == curve.getH &&
      java.util.Arrays.equals(recoveryG.getEncoded(false), curve.getG.getEncoded(false)),
    "B-1058: CustomNamedCurves secp256k1 differs from SECNamedCurves secp256k1"
  )

  // B-1064: libsecp256k1 (Secp256k1Backend) recovers the inputs on which it computes the same function as the JVM path
  // below, and only those; this is the fence, and it is decided here, before the library is asked anything.
  //   - v.toByte is 27 or 28 (checkPointSignValidity, as below): recovery id v - 27, so 27 is the even y (0x02 below)
  //     and 28 the odd y (0x03), as libsecp256k1 reads bit 0 of the id. Ids 2 and 3 (x = r + n) are never asked for.
  //   - the hash is 32 bytes. The JVM path takes e as the whole array, of any length; libsecp256k1 reads exactly 32
  //     bytes (and is told no length), reducing them mod n as the JVM path's u2 does.
  //   - 0 < r < n and 0 < s < n. libsecp256k1 refuses the rest (parse_compact overflow, sig_recover zero check), where
  //     the JVM path recovers keys today: s = 0, s >= n (reduced mod n), r in [n, p) (x = r). Those stay on the JVM.
  // Inside the fence both decode R from x = r with that parity, refuse an x with no curve point, compute
  // Q = r^-1 (sR - eG) and refuse Q at infinity; neither checks low s. ECDSARecoveryDifferential checks it.
  private def recoverPubBytes(
      r: BigInt,
      s: BigInt,
      recId: Byte,
      messageHash: Array[Byte]
  ): Option[Array[Byte]] =
    recoverPubBytesWith(Secp256k1Backend.nativeActive, Secp256k1Backend.recovery, r, s, recId, messageHash)

  /** `recoverPubBytes` with the native recovery as a parameter (tests stand in a failing one). A native call that
    * throws means the library failed, not the signature: the JVM answers, never `None`, and the latch in
    * [[Secp256k1Backend.NativeRecovery]] keeps the library off from then on.
    */
  private[crypto] def recoverPubBytesWith(
      nativeActive: => Boolean,
      native: Secp256k1Backend.NativeRecovery,
      r: BigInt,
      s: BigInt,
      recId: Byte,
      messageHash: Array[Byte]
  ): Option[Array[Byte]] =
    val answered =
      if inNativeDomain(r, s, recId, messageHash) && nativeActive then
        native.recover(messageHash, compactSignature(r, s), recId - negativePointSign)
      else None
    answered.getOrElse(recoverPubBytesJvm(r, s, recId, messageHash))

  /** Whether `recoverPubBytes` may ask libsecp256k1: see the fence above. */
  private[crypto] def inNativeDomain(r: BigInt, s: BigInt, recId: Byte, messageHash: Array[Byte]): Boolean =
    (recId == negativePointSign || recId == positivePointSign) && messageHash.length == 32 &&
      r.signum > 0 && r.bigInteger.compareTo(recoveryOrder) < 0 &&
      s.signum > 0 && s.bigInteger.compareTo(recoveryOrder) < 0

  /** r || s, 32 bytes each, big-endian: the compact form libsecp256k1 parses. Only for 0 <= r, s < 2^256. */
  private[crypto] def compactSignature(r: BigInt, s: BigInt): Array[Byte] =
    val out = new Array[Byte](64)
    def put(x: BigInt, offset: Int): Unit =
      val b = x.bigInteger.toByteArray // big-endian two's complement: a leading 0x00 when the top bit is set
      val len = math.min(b.length, 32)
      System.arraycopy(b, b.length - len, out, offset + 32 - len, len)
    put(r, 0)
    put(s, 32)
    out

  /** The JVM recovery (B-870, B-1058): every input outside the native fence, and every input when the library is not
    * active.
    */
  private[crypto] def recoverPubBytesJvm(
      r: BigInt,
      s: BigInt,
      recId: Byte,
      messageHash: Array[Byte]
  ): Option[Array[Byte]] =
    Try {
      val order = recoveryOrder
      // ignore case when x = r + order because it is negligibly improbable
      // says: https://github.com/paritytech/rust-secp256k1/blob/f998f9a8c18227af200f0f7fdadf8a6560d391ff/depend/secp256k1/src/ecdsa_impl.h#L282
      val xCoordinate = r
      val prime = recoveryPrime

      checkPointSignValidity(recId).flatMap { recovery =>
        if xCoordinate.compareTo(prime) < 0 then
          // R is on the curve: decodePoint takes y = sqrt(x^3 + 7) and throws when x^3 + 7 is not a square. secp256k1's
          // cofactor is 1, so every point of the curve other than O has order n, and R (never O from a compressed
          // encoding) needs no R * n = O subgroup check (B-870 removed it; it could not fail).
          val R = constructPoint(xCoordinate, recovery)
          val e = BigInt(1, messageHash).bigInteger
          // Throws for r = 0 mod n, which the Try turns into None.
          val rInv = r.bigInteger.modInverse(order)
          // Q = r^(-1)(sR - eG) = (s r^(-1) mod n) R + (-e r^(-1) mod n) G, in one interleaved multiplication. R and G
          // have order n, so reducing the scalars mod n gives the same point as the unreduced integers (B-870).
          val u1 = s.bigInteger.multiply(rInv).mod(order)
          val u2 = e.negate().multiply(rInv).mod(order)
          val q = ECAlgorithms.sumOfTwoMultiplies(R, u1, recoveryG, u2)
          // Q = O is not a public key. libsecp256k1 secp256k1_ecdsa_sig_recover returns 0 for it, so core-geth and
          // go-ethereum crypto.Ecrecover fail (transaction_signing.go recoverPlain: invalid sender; tx_setcode.go
          // Authority: authorization skipped). BouncyCastle encodes O as the single byte 0x00, whose tail is empty —
          // every caller would then hash an empty key into the fake address keccak256("")[12:].
          if q.isInfinity then None
          // byte 0 of encoded ECC point indicates that it is uncompressed point, it is part of bouncycastle encoding
          else Some(q.getEncoded(false).tail)
        else None
      }
    }.toOption.flatten

  // The same bytes as before B-1058 (X9IntegerConverter is stateless, and the field is 32 bytes on both curves),
  // decoded on the recovery curve: decodePoint throws for x >= p and when x^3 + 7 is not a square, as before.
  private def constructPoint(xCoordinate: BigInt, recId: Int): ECPoint =
    val compEnc = x9.integerToBytes(xCoordinate.bigInteger, compressedLength)
    compEnc(0) = if recId == ECDSASignature.positivePointSign then 3.toByte else 2.toByte
    recoveryCurve.decodePoint(compEnc)

/** ECDSASignature r and s are same as in documentation where signature is represented by tuple (r, s)
  *
  * The `publicKey` method is also the way to verify the signature: if the key can be retrieved based on the signed
  * message, the signature is correct, otherwise it isn't.
  *
  * @param r
  *   \- x coordinate of ephemeral public key modulo curve order N
  * @param s
  *   \- part of the signature calculated with signer private key
  * @param v
  *   \- signature recovery value (can be recovery ID 27/28 or EIP-155 protected value CHAIN_ID*2+35+{0,1})
  */
case class ECDSASignature(r: BigInt, s: BigInt, v: BigInt):

  /** returns ECC point encoded with on compression and without leading byte indicating compression
    * @param messageHash
    *   message to be signed; should be a hash of the actual data.
    * @param chainId
    *   optional value if you want new signing schema with recovery id calculated with chain id
    * @return
    */
  def publicKey(messageHash: Array[Byte]): Option[Array[Byte]] =
    ECDSASignature.recoverPubBytes(r, s, v.toByte, messageHash)

  /** returns ECC point encoded with on compression and without leading byte indicating compression
    * @param messageHash
    *   message to be signed; should be a hash of the actual data.
    * @return
    */
  def publicKey(messageHash: ByteString): Option[ByteString] =
    ECDSASignature.recoverPubBytes(r, s, v.toByte, messageHash.toArray[Byte]).map(ByteString(_))

  def toBytes: ByteString =
    import ECDSASignature.RLength

    def bigInt2Bytes(b: BigInt) =
      ByteUtils.padLeft(ByteString(b.toByteArray).takeRight(RLength), RLength, 0)

    bigInt2Bytes(r) ++ bigInt2Bytes(s) ++ ByteString(v.toByte)
