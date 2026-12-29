package com.chipprbots.ethereum.crypto

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1064: which backend recovers secp256k1 public keys, and the fence around libsecp256k1.
  *
  * The divergence tests pin the inputs on which libsecp256k1 and the JVM path are different functions (s = 0, s >= n, r
  * in [n, p)): production must keep them on the JVM. If the fence in `ECDSASignature.inNativeDomain` is ever widened to
  * one of them, these fail.
  */
class Secp256k1BackendSpec extends AnyFlatSpec with Matchers:
  import ECDSARecoveryDifferential.{Gx, N, hasPoint, word}

  // The smallest x above n with a curve point. Not RAboveN: that is n itself (n has a point), where r = 0 mod n and the
  // JVM path refuses too.
  private val AboveN: BigInt = Iterator.iterate(N + 1)(_ + 1).find(hasPoint).get

  /** Set in CI, which builds native/crypto before the tests: a library that is missing there fails instead of comparing
    * BouncyCastle with BouncyCastle.
    */
  private val required = sys.env.get("FUKUII_NATIVE_CRYPTO_REQUIRED").contains("1")
  private val choiceSet =
    sys.props.contains(Secp256k1Backend.PropertyName) || sys.env.contains(Secp256k1Backend.EnvironmentVariable)

  private def jvm(r: BigInt, s: BigInt, v: Int, hash: Array[Byte]) =
    ECDSASignature.recoverPubBytesJvm(r, s, v.toByte, hash).map(Hex.toHexString)
  private def production(r: BigInt, s: BigInt, v: Int, hash: Array[Byte]) =
    ECDSASignature(r, s, BigInt(v)).publicKey(hash).map(Hex.toHexString)
  private def raw(r: BigInt, s: BigInt, recId: Int, hash: Array[Byte]) =
    Secp256k1Backend.recoverRaw(hash, ECDSASignature.compactSignature(r, s), recId).map(Hex.toHexString)

  "Secp256k1Backend" should "load the native library where there is a build" taggedAs (UnitTest, CryptoTest) in {
    info(s"${Secp256k1Backend.libraryStatus}; recovery runs on ${Secp256k1Backend.description}")
    if !required then
      assume(Secp256k1Backend.libraryStatus.isRight, "run cargo build --release in native/crypto to test the library")
    Secp256k1Backend.libraryStatus shouldBe Right(())
    Secp256k1Backend.knownAnswerCheck() shouldBe Right(())
  }

  it should "recover on libsecp256k1 by default when it loads, and on the JVM when it does not" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    assume(!choiceSet, s"${Secp256k1Backend.PropertyName} or ${Secp256k1Backend.EnvironmentVariable} is set")
    Secp256k1Backend.resolution.native shouldBe Secp256k1Backend.libraryStatus.isRight
    Secp256k1Backend.warning shouldBe None
  }

  it should "parse the choice, defaulting to native" taggedAs (UnitTest, CryptoTest) in {
    import Secp256k1Backend.Choice
    Secp256k1Backend.parseChoice(None) shouldBe Right(Choice.Native)
    Secp256k1Backend.parseChoice(Some("  ")) shouldBe Right(Choice.Native)
    Secp256k1Backend.parseChoice(Some(" JVM ")) shouldBe Right(Choice.Jvm)
    Secp256k1Backend.parseChoice(Some("native")) shouldBe Right(Choice.Native)
    Secp256k1Backend.parseChoice(Some("auto")).isLeft shouldBe true
  }

  "NativeCrypto" should "name the platform directories the build writes" taggedAs (UnitTest, CryptoTest) in {
    NativeCrypto.platform("Linux", "amd64") shouldBe "linux-x86_64"
    NativeCrypto.platform("Linux", "aarch64") shouldBe "linux-aarch64"
    NativeCrypto.platform("Mac OS X", "x86_64") shouldBe "macos-x86_64"
    NativeCrypto.platform("Mac OS X", "aarch64") shouldBe "macos-aarch64"
    NativeCrypto.platform("Windows 11", "amd64") shouldBe "windows-x86_64"
  }

  "Secp256k1Backend" should "recover on the JVM when told to, when the choice is invalid, and when the library does not load" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    import Secp256k1Backend.Choice
    val forced = Secp256k1Backend.resolve(Right(Choice.Jvm), fail("the library must not be probed"))
    forced.native shouldBe false
    forced.warning shouldBe None

    val invalid = Secp256k1Backend.resolve(Left("bad value"), fail("the library must not be probed"))
    invalid.native shouldBe false
    invalid.warning shouldBe Some("bad value")

    val missing = Secp256k1Backend.resolve(Right(Choice.Native), Left(NativeCrypto.NoBuild))
    missing.native shouldBe false
    missing.description should include("no native build")
    missing.warning shouldBe None

    val broken = Secp256k1Backend.resolve(Right(Choice.Native), Left("the native library did not load: x"))
    broken.native shouldBe false
    broken.warning.getOrElse("") should include("did not load")
  }

  "ECDSASignature.compactSignature" should "write r and s as 32 big-endian bytes each" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    // N - 1 has its top bit set (toByteArray gives 33 bytes); 1 gives one byte.
    val sig = ECDSASignature.compactSignature(N - 1, BigInt(1))
    sig.length shouldBe 64
    BigInt(1, sig.take(32)) shouldBe N - 1
    BigInt(1, sig.drop(32)) shouldBe BigInt(1)
  }

  "ECDSASignature.inNativeDomain" should "admit only v 27/28, a 32-byte hash and 0 < r, s < n" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val h = word(2)
    ECDSASignature.inNativeDomain(Gx, 1, 27, h) shouldBe true
    ECDSASignature.inNativeDomain(N - 1, N - 1, 28, h) shouldBe true
    ECDSASignature.inNativeDomain(Gx, 1, 26, h) shouldBe false
    ECDSASignature.inNativeDomain(Gx, 1, 29, h) shouldBe false
    ECDSASignature.inNativeDomain(Gx, 1, 0, h) shouldBe false
    ECDSASignature.inNativeDomain(Gx, 1, 27, h.take(31)) shouldBe false
    ECDSASignature.inNativeDomain(Gx, 1, 27, h :+ 0.toByte) shouldBe false
    ECDSASignature.inNativeDomain(0, 1, 27, h) shouldBe false
    ECDSASignature.inNativeDomain(N, 1, 27, h) shouldBe false
    ECDSASignature.inNativeDomain(AboveN, 1, 27, h) shouldBe false
    ECDSASignature.inNativeDomain(Gx, 0, 27, h) shouldBe false
    ECDSASignature.inNativeDomain(Gx, N, 27, h) shouldBe false
    ECDSASignature.inNativeDomain(-Gx, 1, 27, h) shouldBe false
  }

  // ── The divergences the fence exists for (libsecp256k1 refuses, the JVM path recovers) ─────────────────────────────

  "libsecp256k1" should "refuse s = 0, where the JVM path (and so production) recovers a key" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    assume(Secp256k1Backend.libraryStatus.isRight, "libsecp256k1 does not load here")
    val h = word(2)
    jvm(Gx, 0, 27, h) shouldBe defined
    raw(Gx, 0, 0, h) shouldBe None
    production(Gx, 0, 27, h) shouldBe jvm(Gx, 0, 27, h)
  }

  it should "refuse s = n, where the JVM path reduces it to 0 and recovers a key" taggedAs (UnitTest, CryptoTest) in {
    assume(Secp256k1Backend.libraryStatus.isRight, "libsecp256k1 does not load here")
    val h = word(2)
    jvm(Gx, N, 27, h) shouldBe defined
    raw(Gx, N, 0, h) shouldBe None
    production(Gx, N, 27, h) shouldBe jvm(Gx, N, 27, h)
  }

  it should "refuse r in [n, p), where the JVM path decodes x = r and recovers a key" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    assume(Secp256k1Backend.libraryStatus.isRight, "libsecp256k1 does not load here")
    val h = word(2)
    jvm(AboveN, 1, 27, h) shouldBe defined
    raw(AboveN, 1, 0, h) shouldBe None
    production(AboveN, 1, 27, h) shouldBe jvm(AboveN, 1, 27, h)
  }

  it should "agree with the JVM path inside the fence: a key, and no key for Q at infinity" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    assume(Secp256k1Backend.libraryStatus.isRight, "libsecp256k1 does not load here")
    // R = G, e = 2: Q = -G. R = G, e = s = 1: Q = O, no key on either.
    raw(Gx, 1, 0, word(2)) shouldBe jvm(Gx, 1, 27, word(2))
    raw(Gx, 1, 0, word(2)) shouldBe defined
    raw(Gx, 1, 0, word(1)) shouldBe None
    jvm(Gx, 1, 27, word(1)) shouldBe None
  }

  // ── Call-time failure ──────────────────────────────────────────────────────────────────────────────────────────────

  "The native recovery latch" should "answer a native throw on the JVM, report it once and stop calling" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val cases = Seq((Gx, BigInt(1), 27, word(2)), (Gx, BigInt(1), 28, word(3)), (Gx, BigInt(2), 27, word(5)))
    cases.foreach((r, s, v, h) => jvm(r, s, v, h) shouldBe defined)
    for thrown <- Seq[Throwable](new RuntimeException("native failure"), new UnsatisfiedLinkError("library gone")) do
      var calls = 0
      var reported = Vector.empty[Throwable]
      val native = Secp256k1Backend.NativeRecovery(
        (_, _, _) =>
          calls += 1; throw thrown
        ,
        e => reported :+= e
      )
      cases.foreach { (r, s, v, h) =>
        ECDSASignature.recoverPubBytesWith(true, native, r, s, v.toByte, h).map(Hex.toHexString) shouldBe
          jvm(r, s, v, h)
      }
      calls shouldBe 1
      reported shouldBe Vector(thrown)
      native.disabled shouldBe true
  }

  it should "keep a native refusal as no key, not ask the JVM, and stay on" taggedAs (UnitTest, CryptoTest) in {
    var calls = 0
    val native =
      Secp256k1Backend.NativeRecovery(
        (_, _, _) =>
          calls += 1; None
        ,
        e => fail(s"reported $e")
      )
    jvm(Gx, 1, 27, word(2)) shouldBe defined
    ECDSASignature.recoverPubBytesWith(true, native, Gx, 1, 27, word(2)) shouldBe None
    ECDSASignature.recoverPubBytesWith(true, native, Gx, 1, 27, word(2)) shouldBe None
    calls shouldBe 2
    native.disabled shouldBe false
  }

  it should "not be asked outside the fence or when the library is not active" taggedAs (UnitTest, CryptoTest) in {
    val native = Secp256k1Backend.NativeRecovery((_, _, _) => fail("asked"), e => fail(s"reported $e"))
    ECDSASignature.recoverPubBytesWith(true, native, Gx, 0, 27, word(2)).map(Hex.toHexString) shouldBe
      jvm(Gx, 0, 27, word(2))
    ECDSASignature.recoverPubBytesWith(false, native, Gx, 1, 27, word(2)).map(Hex.toHexString) shouldBe
      jvm(Gx, 1, 27, word(2))
  }
