package com.chipprbots.ethereum.crypto

import scala.collection.mutable.ArrayBuffer
import scala.util.Random
import scala.util.Try

import org.bouncycastle.asn1.x9.X9IntegerConverter
import org.bouncycastle.math.ec.ECAlgorithms
import org.bouncycastle.math.ec.ECCurve
import org.bouncycastle.math.ec.ECPoint
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1058: the cost of one secp256k1 public-key recovery (sender recovery, ECRECOVER, discovery) on this JVM, the
  * production path (`ECDSASignature.publicKey`, BouncyCastle's custom `SecP256K1Curve`) against the same algorithm on
  * the generic `ECCurve.Fp` curve it replaced (`crypto.curve`, as `recoverPubBytes` stood at e7f1336366). The
  * assertions are about outcomes only (both recover every signer), never about time.
  *
  * `sbt "Benchmark / testOnly *Secp256k1RecoveryBenchmark"`; read the `[SECP256K1-RECOVERY]` lines.
  */
// scalastyle:off magic.number
class Secp256k1RecoveryBenchmark extends AnyFlatSpec with Matchers:

  /** `recoverPubBytes` at e7f1336366 (B-870, before B-1058), on the generic curve; v is 27 or 28 here. */
  private def genericRecover(sig: ECDSASignature, hash: Array[Byte]): Option[Array[Byte]] =
    Try {
      val order = curve.getCurve.getOrder
      val x9 = new X9IntegerConverter
      val compEnc = x9.integerToBytes(sig.r.bigInteger, 1 + x9.getByteLength(curve.getCurve))
      compEnc(0) = if sig.v == 28 then 3.toByte else 2.toByte
      val prime = curve.getCurve.asInstanceOf[ECCurve.Fp].getQ
      require(sig.r.bigInteger.compareTo(prime) < 0)
      val R: ECPoint = curve.getCurve.decodePoint(compEnc)
      val e = BigInt(1, hash).bigInteger
      val rInv = sig.r.bigInteger.modInverse(order)
      val u1 = sig.s.bigInteger.multiply(rInv).mod(order)
      val u2 = e.negate().multiply(rInv).mod(order)
      val q = ECAlgorithms.sumOfTwoMultiplies(R, u1, curve.getG, u2)
      if q.isInfinity then None else Some(q.getEncoded(false).tail)
    }.toOption.flatten

  final private case class Stats(runs: Int, median: Long, p99: Long, min: Long):
    def line: String =
      f"median ${median / 1e3}%,.1f us, p99 ${p99 / 1e3}%,.1f us, min ${min / 1e3}%,.1f us ($runs runs)"

  @volatile private var sink: Int = 0

  /** Warm up for `warmupMs` (at least 1,000 runs), then time runs for `measureMs` (at least 1,000, at most 50,000). */
  private def measure(warmupMs: Long = 3_000, measureMs: Long = 5_000)(f: Int => Option[Array[Byte]]): Stats =
    val maxRuns = 50_000
    var i = 0
    var start = System.nanoTime()
    while i < 1_000 || System.nanoTime() - start < warmupMs * 1_000_000L do
      sink ^= f(i).fold(0)(_.length)
      i += 1
    val times = ArrayBuffer.empty[Long]
    start = System.nanoTime()
    while times.size < 1_000 || (System.nanoTime() - start < measureMs * 1_000_000L && times.size < maxRuns) do
      val t0 = System.nanoTime()
      sink ^= f(i).fold(0)(_.length)
      times += System.nanoTime() - t0
      i += 1
    if sink == Int.MinValue then info("[SECP256K1-RECOVERY] sink")
    val sorted = times.sorted
    Stats(sorted.size, sorted(sorted.size / 2), sorted(sorted.size * 99 / 100), sorted.head)

  // 512 real signatures over random hashes, each with its own key (fixed seed), as a transaction carries them.
  private val rnd = new Random(1058L)
  private val inputs: Vector[(ECDSASignature, Array[Byte], Array[Byte])] = Vector.fill(512) {
    val prv = Array.fill[Byte](32)(rnd.nextInt().toByte)
    prv(0) = (prv(0) & 0x7f).toByte // below n
    prv(31) = (prv(31) | 1).toByte // not zero
    val keyPair = keyPairFromPrvKey(prv)
    val hash = Array.fill[Byte](32)(rnd.nextInt().toByte)
    (ECDSASignature.sign(hash, keyPair), hash, pubKeyFromKeyPair(keyPair))
  }

  "secp256k1 public-key recovery" should "be timed per call, custom curve against generic curve" taggedAs (
    BenchmarkTest
  ) in {
    inputs.foreach { (sig, hash, pub) =>
      sig.publicKey(hash).map(_.toSeq) shouldBe Some(pub.toSeq)
      genericRecover(sig, hash).map(_.toSeq) shouldBe Some(pub.toSeq)
    }
    def input(i: Int) = inputs(i & 511)
    val custom = measure() { i =>
      val (sig, hash, _) = input(i)
      sig.publicKey(hash)
    }
    val generic = measure() { i =>
      val (sig, hash, _) = input(i)
      genericRecover(sig, hash)
    }
    info(s"[SECP256K1-RECOVERY] custom curve (production) | ${custom.line}")
    info(s"[SECP256K1-RECOVERY] generic curve (before B-1058) | ${generic.line}")
    info(f"[SECP256K1-RECOVERY] median ratio generic / custom | ${generic.median.toDouble / custom.median}%.2fx")
  }
