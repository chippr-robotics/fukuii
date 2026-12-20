package com.chipprbots.ethereum.crypto

import scala.util.Random
import scala.util.Try

import org.bouncycastle.asn1.x9.X9IntegerConverter
import org.bouncycastle.math.ec.ECAlgorithms
import org.bouncycastle.math.ec.ECCurve
import org.bouncycastle.math.ec.ECPoint
import org.bouncycastle.util.encoders.Hex

/** secp256k1 public-key recovery against the code it replaced, three times over:
  *
  *   - B-870: the combined multiplication against the four-multiplication code. [[Reference]] is
  *     `ECDSASignature.recoverPubBytes` (with its two private helpers) as it stood at f66e4bba, before B-870.
  *   - B-1058: BouncyCastle's custom secp256k1 curve (`CustomNamedCurves`, `SecP256K1Curve`) against the generic one
  *     (`SECNamedCurves`, `ECCurve.Fp`, the package's `curve`). [[B870]] is `recoverPubBytes` as it stood at
  *     e7f1336366, before B-1058: B-870's combined multiplication on the generic curve.
  *   - B-1064: libsecp256k1 (Besu's JNA binding) against both, on every case inside the native fence
  *     (`ECDSASignature.inNativeDomain`), called directly, and the JVM path called directly on every case.
  *
  * Both references are copied verbatim and run on the package's generic `curve`, so neither shares the production curve
  * object. Every case is run through the production path, `ECDSASignature(r, s, v).publicKey(hash)`, and through each
  * reference with the same `v.toByte` that `publicKey` passes; all of them must give the same `Option` of the same
  * bytes.
  * Every input is generated from a fixed seed. `ECDSARecoveryDifferentialSpec` runs a subset in the commit gate;
  * `ECDSARecoveryDifferentialFullSpec` (tag `DifferentialTest`) runs the full counts.
  */
object ECDSARecoveryDifferential:

  /** `ECDSASignature.recoverPubBytes`, `checkPointSignValidity` and `constructPoint` at f66e4bba, verbatim. */
  object Reference:
    private val allowedPointSigns: Set[Byte] = ECDSASignature.allowedPointSigns

    private def checkPointSignValidity(pointSign: Byte): Option[Byte] =
      Some(pointSign).filter(pointSign => allowedPointSigns.contains(pointSign))

    def recoverPubBytes(
        r: BigInt,
        s: BigInt,
        recId: Byte,
        messageHash: Array[Byte]
    ): Option[Array[Byte]] =
      Try {
        val order = curve.getCurve.getOrder
        // ignore case when x = r + order because it is negligibly improbable
        // says: https://github.com/paritytech/rust-secp256k1/blob/f998f9a8c18227af200f0f7fdadf8a6560d391ff/depend/secp256k1/src/ecdsa_impl.h#L282
        val xCoordinate = r
        val curveFp = curve.getCurve.asInstanceOf[ECCurve.Fp]
        val prime = curveFp.getQ

        checkPointSignValidity(recId).flatMap { recovery =>
          if xCoordinate.compareTo(prime) < 0 then
            val R = constructPoint(xCoordinate, recovery)
            if R.multiply(order).isInfinity then
              val e = BigInt(1, messageHash)
              val rInv = r.modInverse(order)
              // Q = r^(-1)(sR - eG)
              val q = R.multiply(s.bigInteger).subtract(curve.getG.multiply(e.bigInteger)).multiply(rInv.bigInteger)
              // Q = O is not a public key. libsecp256k1 secp256k1_ecdsa_sig_recover returns 0 for it, so core-geth and
              // go-ethereum crypto.Ecrecover fail (transaction_signing.go recoverPlain: invalid sender; tx_setcode.go
              // Authority: authorization skipped). BouncyCastle encodes O as the single byte 0x00, whose tail is empty —
              // every caller would then hash an empty key into the fake address keccak256("")[12:].
              if q.isInfinity then None
              // byte 0 of encoded ECC point indicates that it is uncompressed point, it is part of bouncycastle encoding
              else Some(q.getEncoded(false).tail)
            else None
          else None
        }
      }.toOption.flatten

    private def constructPoint(xCoordinate: BigInt, recId: Int): ECPoint =
      val x9 = new X9IntegerConverter
      val compEnc = x9.integerToBytes(xCoordinate.bigInteger, 1 + x9.getByteLength(curve.getCurve))
      compEnc(0) = if recId == ECDSASignature.positivePointSign then 3.toByte else 2.toByte
      curve.getCurve.decodePoint(compEnc)

  /** `ECDSASignature.recoverPubBytes` and `constructPoint` at e7f1336366 (B-870, before B-1058), verbatim: the combined
    * multiplication on the generic curve.
    */
  object B870:
    private val allowedPointSigns: Set[Byte] = ECDSASignature.allowedPointSigns

    private def checkPointSignValidity(pointSign: Byte): Option[Byte] =
      Some(pointSign).filter(pointSign => allowedPointSigns.contains(pointSign))

    def recoverPubBytes(
        r: BigInt,
        s: BigInt,
        recId: Byte,
        messageHash: Array[Byte]
    ): Option[Array[Byte]] =
      Try {
        val order = curve.getCurve.getOrder
        val xCoordinate = r
        val curveFp = curve.getCurve.asInstanceOf[ECCurve.Fp]
        val prime = curveFp.getQ

        checkPointSignValidity(recId).flatMap { recovery =>
          if xCoordinate.compareTo(prime) < 0 then
            val R = constructPoint(xCoordinate, recovery)
            val e = BigInt(1, messageHash).bigInteger
            val rInv = r.bigInteger.modInverse(order)
            val u1 = s.bigInteger.multiply(rInv).mod(order)
            val u2 = e.negate().multiply(rInv).mod(order)
            val q = ECAlgorithms.sumOfTwoMultiplies(R, u1, curve.getG, u2)
            if q.isInfinity then None
            else Some(q.getEncoded(false).tail)
          else None
        }
      }.toOption.flatten

    private def constructPoint(xCoordinate: BigInt, recId: Int): ECPoint =
      val x9 = new X9IntegerConverter
      val compEnc = x9.integerToBytes(xCoordinate.bigInteger, 1 + x9.getByteLength(curve.getCurve))
      compEnc(0) = if recId == ECDSASignature.positivePointSign then 3.toByte else 2.toByte
      curve.getCurve.decodePoint(compEnc)

  final case class Case(label: String, r: BigInt, s: BigInt, v: BigInt, hash: Array[Byte]):
    override def toString: String =
      s"$label: r=${r.toString(16)} s=${s.toString(16)} v=$v hash=${Hex.toHexString(hash)}"

  /** How a set of cases came out: the mismatches (at most `MaxReported` listed), how many recovered a key, and on how
    * many libsecp256k1 was asked directly (B-1064: the cases inside the native fence, when the library loads).
    */
  final case class Outcome(cases: Int, recovered: Int, mismatches: Vector[String], nativeCases: Int = 0)

  private val MaxReported = 20

  def current(c: Case): Option[String] = ECDSASignature(c.r, c.s, c.v).publicKey(c.hash).map(Hex.toHexString)
  def reference(c: Case): Option[String] = Reference.recoverPubBytes(c.r, c.s, c.v.toByte, c.hash).map(Hex.toHexString)
  def b870(c: Case): Option[String] = B870.recoverPubBytes(c.r, c.s, c.v.toByte, c.hash).map(Hex.toHexString)

  /** The JVM path (B-1058's custom curve) called directly: production runs it only outside the native fence once
    * libsecp256k1 is active, so it is compared on every case here.
    */
  def jvm(c: Case): Option[String] =
    ECDSASignature.recoverPubBytesJvm(c.r, c.s, c.v.toByte, c.hash).map(Hex.toHexString)

  /** Whether libsecp256k1 can be called on this platform (B-1064). */
  def nativeLoads: Boolean = Secp256k1Backend.libraryStatus.isRight

  /** libsecp256k1 called directly, for a case inside the native fence (B-1064); `None` when not asked: outside the
    * fence, or no library.
    */
  def native(c: Case): Option[Option[String]] =
    val v = c.v.toByte
    if nativeLoads && ECDSASignature.inNativeDomain(c.r, c.s, v, c.hash) then
      Some(
        Secp256k1Backend
          .recoverRaw(c.hash, ECDSASignature.compactSignature(c.r, c.s), v - ECDSASignature.negativePointSign)
          .map(Hex.toHexString)
      )
    else None

  /** Runs every case through the production path, the JVM path, both references and, inside the native fence,
    * libsecp256k1; a case mismatches when any of them differs.
    */
  def compare(cases: Iterator[Case]): Outcome =
    var n = 0
    var recovered = 0
    var nativeCases = 0
    val mismatches = Vector.newBuilder[String]
    var reported = 0
    cases.foreach { c =>
      n += 1
      val (now, before, generic, onJvm, direct) = (current(c), reference(c), b870(c), jvm(c), native(c))
      if now.isDefined then recovered += 1
      if direct.isDefined then nativeCases += 1
      if now != before || now != generic || now != onJvm || direct.exists(_ != now) then
        if reported < MaxReported then
          mismatches += s"$c -> current $now, pre-B-870 reference $before, B-870 (generic curve) $generic, " +
            s"JVM path $onJvm, libsecp256k1 ${direct.fold("not asked")(_.toString)}"
        reported += 1
    }
    val listed = mismatches.result()
    Outcome(
      n,
      recovered,
      if reported > listed.size then listed :+ s"... ${reported - listed.size} more" else listed,
      nativeCases
    )

  // ── Constants ─────────────────────────────────────────────────────────────────────────────────────────────────────

  val N: BigInt = BigInt(curve.getN)
  val P: BigInt = BigInt(curve.getCurve.getField.getCharacteristic)
  val Gx: BigInt = BigInt(curve.getG.getAffineXCoord.toBigInteger)
  val Two256: BigInt = BigInt(2).pow(256)

  /** Whether `x` (in [0, p)) is the x-coordinate of a curve point: x^3 + 7 is a square mod p (Euler's criterion). */
  def hasPoint(x: BigInt): Boolean =
    val rhs = (x.pow(3) + 7).mod(P)
    rhs == 0 || rhs.modPow((P - 1) / 2, P) == 1

  /** The smallest x in [n, p) with a curve point: the "x = r + n" range the recovery keeps ignoring. */
  val RAboveN: BigInt = Iterator.iterate(N)(_ + 1).find(hasPoint).get

  /** The smallest x with no curve point. */
  val NoPointX: BigInt = Iterator.iterate(BigInt(0))(_ + 1).find(x => !hasPoint(x)).get

  def word(x: BigInt): Array[Byte] =
    val b = x.toByteArray.takeRight(32)
    Array.fill[Byte](32 - b.length)(0) ++ b

  // ── Edge inputs ───────────────────────────────────────────────────────────────────────────────────────────────────

  private val fixed = new Random(870L)

  /** secp256k1's endomorphism constant: beta^3 = 1 mod p, and (beta x, y) = lambda (x, y). */
  val Beta: BigInt = BigInt("7ae96a2b657c07106e64479eac3434e99cf0497512f58995c1396c28719501ee", 16)

  /** The x-coordinates of lambda G and lambda^2 G. With one of them as r, R is the endomorphism image of G (or its
    * negative), so entries of the interleaved multiplication's tables for R and for G coincide, and its additions can
    * meet P + P and P + (-P).
    */
  val LambdaGx: BigInt = (Beta * Gx).mod(P)
  val Lambda2Gx: BigInt = (Beta * Beta * Gx).mod(P)

  val EdgeR: Seq[BigInt] =
    Seq(
      BigInt(0),
      1,
      2,
      Gx,
      LambdaGx,
      Lambda2Gx,
      N - 2,
      N - 1,
      N,
      N + 1,
      RAboveN,
      P - 1,
      P,
      P + 1,
      Two256 - 1,
      Two256,
      -1,
      -Gx,
      NoPointX
    )
  val EdgeS: Seq[BigInt] =
    Seq(BigInt(0), 1, 2, N / 2, N / 2 + 1, N - 2, N - 1, N, N + 1, P - 1, P, P + 1, Two256 - 1, Two256, -1, -(N - 1))
  val EdgeHash: Seq[(String, Array[Byte])] = Seq(
    "empty" -> Array.emptyByteArray,
    "0x01 (1 byte)" -> Array[Byte](1),
    "word 0" -> word(0),
    "word 1" -> word(1),
    "word Gx" -> word(Gx),
    "word n-1" -> word(N - 1),
    "word n" -> word(N),
    "word n+1" -> word(N + 1),
    "word p-1" -> word(P - 1),
    "word p" -> word(P),
    "word p+1" -> word(P + 1),
    "word 2^256-1" -> word(Two256 - 1),
    "2^256 (33 bytes)" -> (Array[Byte](1) ++ new Array[Byte](32)),
    "20 random bytes" -> Array.fill[Byte](20)(fixed.nextInt().toByte),
    "64 random bytes" -> Array.fill[Byte](64)(fixed.nextInt().toByte)
  )

  /** v as `publicKey` receives it: 27/28 recover; the rest are refused by `checkPointSignValidity`. 283 and 284
    * truncate to 27 and 28 in `v.toByte`.
    */
  val EdgeV: Seq[BigInt] = Seq(27, 28, 0, 1, 26, 29, 30, 255, 283, 284).map(BigInt(_))

  def edgeGrid: Iterator[Case] =
    for
      r <- EdgeR.iterator
      s <- EdgeS.iterator
      (hl, h) <- EdgeHash.iterator
      v <- EdgeV.iterator
    yield Case(s"edge [$hl]", r, s, v, h)

  // ── B-1058: the custom curve's field (eight 32-bit limbs, its own reduction mod p) ──────────────────────────────

  /** 2^(32k) - 1, 2^(32k) and 2^(32k) + 1 for k = 1..7: values whose 32-bit limbs carry or borrow across every limb
    * boundary of the custom curve's field representation.
    */
  val LimbBoundaries: Seq[BigInt] =
    for
      k <- 1 to 7
      d <- Seq(-1, 0, 1)
    yield BigInt(2).pow(32 * k) + d

  /** The x-coordinates in [p - 2^16, p) with a curve point, nearest p first, at most 8: the top of the field, where the
    * custom reduction's final subtraction of p decides the result.
    */
  val BelowP: Seq[BigInt] = Iterator.iterate(P - 1)(_ - 1).take(1 << 16).filter(hasPoint).take(8).toSeq

  /** r at limb boundaries and just below p, against s and hash words at limb boundaries, v 27 and 28. */
  def limbEdges: Iterator[Case] =
    for
      r <- (LimbBoundaries ++ BelowP).iterator
      s <- Iterator(BigInt(1), N - 1, BigInt(2).pow(128) + 1, BigInt(2).pow(224) - 1)
      h <- Iterator(1, 3, 5, 7).map(k => BigInt(2).pow(32 * k) - 1) ++ Iterator(BigInt(2).pow(64), P - 1)
      v <- Iterator(BigInt(27), BigInt(28))
    yield Case("limb edge", r, s, v, word(h))

  /** Vectors already in the repository: ECDSASignatureSpec's, and PrecompiledContractsSpec's ECRECOVER ones. */
  def repoVectors: Iterator[Case] =
    def h(x: String) = BigInt(x, 16)
    val (vh, vr, vs) = (
      Hex.decode("18c547e4f7b0f325ad1e56f57e26c745b09a3e503d86e00e5255ff7f715d3d1c"),
      h("73b1693892219d736caba55bdb67216e485557ea6b6af75f37096c9aa6a5a75f"),
      h("eeb940b1d03b21e36b0e47e79769f095fe2ab855bd91e3a38756b7d75a9c4549")
    )
    val ecrecover = for
      (r, s) <- Seq(
        vr -> vs,
        vr -> (N - vs),
        vr -> BigInt(0),
        vr -> N,
        vr -> (N + 1),
        vr -> (Two256 - 1),
        BigInt(0) -> vs
      ) ++
        Seq(N -> vs, RAboveN -> vs, P -> vs)
      v <- Seq(0, 1, 26, 27, 28, 29, 27 + 256, 28 << 8)
    yield Case("ECRECOVER vector", r, s, BigInt(v), vh)
    val spec = Seq(
      Case(
        "go-ethereum transaction",
        h("f3af65a23fbf207b933d3c962381aa50e0ac19649c59c1af1655e592a8d95401"),
        h("53629a403579f5ce57bcbefba2616b1c6156d308ddcd37372c94943fdabeda97"),
        28,
        Hex.decode("5a1465f4683bf2c18fc72c0789239c0f52b3ceac666ca9551cf265a11abe912c")
      ),
      Case(
        "tx 74c45d0c (v = 0x1f)",
        h("fbe3df0cf030655d817a89936850d1cc00c07c35d3b21be73cfe9a730ea8b753"),
        h("62d73b6a92ac23ff514315fad795bbac6d485481d356329d71467e93c87dfa42"),
        0x1f,
        Hex.decode("2bb3925f178aa22c11435c61899e134fb7b1227016274b5f7b9d85c4469130ba")
      ),
      Case(
        "invalid point compression",
        h("149a2046f51f5d043633664d76eef4f99cdba8e53851dcda57224dfe8770f98a"),
        h("a8898478e9aae9fadb71c7ab5451d47d2efa4199fc26ecc1da62ce8fb77e06f1"),
        28,
        Hex.decode("a1ede9cdf0b6fe37a384b265dce6b74a7464f11799dcee022f628450a19cf4eb")
      ),
      Case("infinity, R = G", Gx, 1, 27, word(1)),
      Case("infinity, R = -G", Gx, N - 1, 28, word(1)),
      Case("R = G, hash 2", Gx, 1, 27, word(2)),
      Case("infinity, R = G, s = 1 + n, hash n + 1", Gx, N + 1, 27, word(N + 1))
    )
    (ecrecover ++ spec).iterator

  // ── Generated inputs (fixed seeds) ────────────────────────────────────────────────────────────────────────────────

  private def randomBelow(rnd: Random, bound: BigInt): BigInt =
    Iterator.continually(BigInt(bound.bitLength, rnd)).find(_ < bound).get

  /** `count` real signatures, each over a random 32-byte hash with its own key, as signed (low s), with the other v,
    * and as the high-s twin with v flipped (the same key). Also checks the signed form recovers the signer's key.
    */
  def validSignatures(seed: Long, count: Int): Iterator[Case] =
    val rnd = new Random(seed)
    Iterator.range(0, count).flatMap { i =>
      val prv = randomBelow(rnd, N - 1) + 1
      val keyPair = keyPairFromPrvKey(word(prv))
      val hash = Array.fill[Byte](32)(rnd.nextInt().toByte)
      val sig = ECDSASignature.sign(hash, keyPair)
      val other = if sig.v == 27 then BigInt(28) else BigInt(27)
      val pub = Hex.toHexString(pubKeyFromKeyPair(keyPair))
      val signed = Case(s"signature $i (as signed)", sig.r, sig.s, sig.v, hash)
      require(current(signed).contains(pub), s"$signed does not recover its signer")
      Iterator(
        signed,
        Case(s"signature $i (other v)", sig.r, sig.s, other, hash),
        Case(s"signature $i (high-s twin)", sig.r, N - sig.s, other, hash)
      )
    }

  /** Random (r, s, hash, v) not from a signature: r and s uniform 256-bit words, a random 32-byte hash, v 27 or 28. */
  def randomTriples(seed: Long, count: Int): Iterator[Case] =
    val rnd = new Random(seed)
    Iterator.range(0, count).map { i =>
      Case(
        s"random triple $i",
        BigInt(256, rnd),
        BigInt(256, rnd),
        BigInt(27 + rnd.nextInt(2)),
        Array.fill[Byte](32)(rnd.nextInt().toByte)
      )
    }

  /** Random x-coordinates in [0, p) with no curve point: decodePoint throws, so the result is None. */
  def noPointXs(seed: Long, count: Int): Iterator[Case] =
    val rnd = new Random(seed)
    Iterator
      .continually(randomBelow(rnd, P))
      .filterNot(hasPoint)
      .take(count)
      .zipWithIndex
      .map { (x, i) =>
        Case(
          s"no point $i",
          x,
          BigInt(256, rnd),
          BigInt(27 + rnd.nextInt(2)),
          Array.fill[Byte](32)(rnd.nextInt().toByte)
        )
      }

  /** Random r in [n, p) with a curve point (recovery uses x = r there), random s, hash and v. */
  def aboveN(seed: Long, count: Int): Iterator[Case] =
    val rnd = new Random(seed)
    Iterator
      .continually(N + randomBelow(rnd, P - N))
      .filter(hasPoint)
      .take(count)
      .zipWithIndex
      .map { (x, i) =>
        Case(
          s"r in [n, p) $i",
          x,
          BigInt(256, rnd),
          BigInt(27 + rnd.nextInt(2)),
          Array.fill[Byte](32)(rnd.nextInt().toByte)
        )
      }
