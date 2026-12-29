package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.NativeCrypto
import com.chipprbots.ethereum.crypto.zksnark.Bn254Backend
import com.chipprbots.ethereum.crypto.zksnark.Bn254Backend.*
import com.chipprbots.ethereum.crypto.zksnark.Bn254Native
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.PrecompiledContracts.*

/** B-872: the BN254 precompiles give the JVM code's result whatever the native library does, and no failure of the
  * library is taken for a rejected input.
  */
class Bn254BackendSpec extends AnyFlatSpec with Matchers:

  private def word(x: BigInt): String = f"${x.bigInteger}%064x"
  private val g = word(1) + word(2)
  private val q =
    "198e9393920d483a7260bfb731fb5d25f1aa493335a9e71297e485b7aef312c21800deef121f1e76426a00665e5c4479674322d4f75edadd46debd5cd992f6ed" +
      "090689d0585ff075ec9e99ad690c3395bc4b313370b38ef355acdadcd122975b12c85ea5db8c6deb4aab71808dcb408fe3d1e7690c43d37b4ce6cc0166fa7daa"
  private def bytes(h: String): ByteString = ByteString(Hex.decode(h))

  /** Operations that answer as told, and count their calls. */
  private class Stub(answer: => Nothing) extends Operations:
    var calls = 0
    private def called: Nothing =
      calls += 1; answer
    def ecAdd(input: Array[Byte]): Option[Array[Byte]] = called
    def ecMul(input: Array[Byte]): Option[Array[Byte]] = called
    def ecPairing(input: Array[Byte]): Option[Boolean] = called

  /** Every input shape a contract can send: exact, short, empty, long, and rejected ones. */
  private val adds = Seq(g + g, g, "", g + g + "ff" * 40, g.take(100), g + word(1) + word(1), "ff" * 128).map(bytes)
  private val muls = Seq(g + word(5), g, "", g + word(5) + "ff" * 40, g + "05", word(1) + word(1) + word(5)).map(bytes)
  private val pairings = Seq("", g + q, g + q + word(0) * 6, g + q + "00", g + q + word(0) * 5, word(1) * 6).map(bytes)

  private def sameAsJvm(native: Guarded): Unit =
    adds.foreach(i => withClue(s"add $i: ")(Bn128Add.exec(i, native) shouldBe Bn128Add.execJvm(i)))
    muls.foreach(i => withClue(s"mul $i: ")(Bn128Mul.exec(i, native) shouldBe Bn128Mul.execJvm(i)))
    pairings.foreach(i => withClue(s"pairing $i: ")(Bn128Pairing.exec(i, native) shouldBe Bn128Pairing.execJvm(i)))

  "The BN254 precompiles" should "run on the library in this build, and give the JVM code's results" taggedAs (
    UnitTest,
    VMTest
  ) in {
    info(s"BN254 runs on ${Bn254Backend.description}")
    if !sys.env.get("FUKUII_NATIVE_CRYPTO_REQUIRED").contains("1") then
      assume(Bn254Native.library.isRight, "no native build: run cargo build --release in native/crypto")
    Bn254Native.library.isRight shouldBe true
    if !sys.env.get(Bn254Backend.EnvironmentVariable).contains("jvm") then
      Bn254Backend.resolution.warning shouldBe None
      Bn254Backend.nativeActive shouldBe true
    sameAsJvm(Bn254Backend.guarded)
    // both verdicts are among the inputs above
    adds.map(Bn128Add.execJvm(_).isEmpty).distinct should have size 2
    muls.map(Bn128Mul.execJvm(_).isEmpty).distinct should have size 2
    pairings.map(Bn128Pairing.execJvm(_)).distinct should have size 3
  }

  it should "take the library's verdict, a rejection too, without asking the JVM code" taggedAs (UnitTest, VMTest) in {
    val said = Array.fill[Byte](64)(7)
    val answers = new Operations:
      def ecAdd(input: Array[Byte]): Option[Array[Byte]] = Some(said)
      def ecMul(input: Array[Byte]): Option[Array[Byte]] = None
      def ecPairing(input: Array[Byte]): Option[Boolean] = Some(false)
    val native = Guarded(Some(answers), _ => fail("nothing failed"))
    Bn128Add.exec(adds.head, native) shouldBe Some(ByteString(said))
    Bn128Mul.exec(muls.head, native) shouldBe None
    Bn128Pairing.exec(ByteString.empty, native) shouldBe Some(ByteString(new Array[Byte](32)))
  }

  it should "agree with the JVM code on inputs of every length" taggedAs (UnitTest, VMTest) in {
    val rnd = new scala.util.Random(872)
    val native = Bn254Backend.guarded
    // a valid input cut or filled at each length: padding, `take` and the 192-byte rule decide the outcome
    val (addition, multiplication) = (bytes(g + g + "ab" * 140), bytes(g + word(77) + "cd" * 170))
    for n <- 0 to 260 do
      withClue(s"$n bytes: ") {
        Bn128Add.exec(addition.take(n), native) shouldBe Bn128Add.execJvm(addition.take(n))
        Bn128Mul.exec(multiplication.take(n), native) shouldBe Bn128Mul.execJvm(multiplication.take(n))
        val any = ByteString(rnd.nextBytes(n))
        Bn128Pairing.exec(any, native) shouldBe Bn128Pairing.execJvm(any)
      }
  }

  it should "run on the JVM code when there is no library" taggedAs (UnitTest, VMTest) in
    sameAsJvm(Guarded(None, _ => fail("nothing was called")))

  for (what, failure) <- Seq[(String, () => Throwable)](
      "a panic" -> (() => new NativeCrypto.Fault("fukuii_bn254_add", -1)),
      "an exception" -> (() => new IllegalStateException("broken")),
      "a linkage error" -> (() => new UnsatisfiedLinkError("gone"))
    )
  do
    it should s"run on the JVM code from the first call that fails with $what" taggedAs (UnitTest, VMTest) in {
      for first <- Seq[Guarded => Any](
          native => Bn128Add.exec(adds.head, native) shouldBe Bn128Add.execJvm(adds.head),
          native => Bn128Mul.exec(muls.head, native) shouldBe Bn128Mul.execJvm(muls.head),
          native => Bn128Pairing.exec(pairings(1), native) shouldBe Bn128Pairing.execJvm(pairings(1))
        )
      do
        val library = new Stub(throw failure())
        val reports = scala.collection.mutable.Buffer.empty[String]
        val native = Guarded(Some(library), reports += _)
        first(native)
        native.disabled shouldBe true
        sameAsJvm(native)
        library.calls shouldBe 1
        reports should have size 1
        reports.head should include("Keccak-256")
    }

  it should "let an OutOfMemoryError and a StackOverflowError through" taggedAs (UnitTest, VMTest) in {
    val native = Guarded(Some(new Stub(throw new StackOverflowError)), _ => fail("reported"))
    a[StackOverflowError] should be thrownBy Bn128Add.exec(adds.head, native)
    val full = Guarded(Some(new Stub(throw new OutOfMemoryError)), _ => fail("reported"))
    an[OutOfMemoryError] should be thrownBy Bn128Pairing.exec(pairings(1), full)
    native.disabled || full.disabled shouldBe false
  }

  "The choice" should "be the library by default, the JVM on request, and never an invalid one" taggedAs (
    UnitTest,
    VMTest
  ) in {
    def probed: Either[String, Operations] = fail("the library was probed")
    resolve(Some(" JVM "), probed).native shouldBe None
    resolve(Some("gnark"), probed).warning.get should include("'gnark'")
    val absent = resolve(None, Left("no native build for plan9-mips"))
    (absent.native, absent.warning) shouldBe ((None, None))
    absent.description should include("plan9-mips")

    val broken = resolve(None, Left("the native library did not load: x"))
    broken.native shouldBe None
    broken.warning.getOrElse("") should include("did not load")
  }

  it should "refuse a library that fails, or is wrong on, its known answers" taggedAs (UnitTest, VMTest) in {
    val throws = resolve(None, Right(new Stub(throw new NativeCrypto.Fault("f", -1))))
    (throws.native, throws.warning.isDefined) shouldBe ((None, true))
    // wrong in one way at a time: rejects all, accepts every pairing, refuses none
    val rejects = new Operations:
      def ecAdd(input: Array[Byte]): Option[Array[Byte]] = None
      def ecMul(input: Array[Byte]): Option[Array[Byte]] = None
      def ecPairing(input: Array[Byte]): Option[Boolean] = None
    val holds = new Operations:
      def ecAdd(input: Array[Byte]): Option[Array[Byte]] = Bn128Add.execJvm(ByteString(input)).map(_.toArray)
      def ecMul(input: Array[Byte]): Option[Array[Byte]] = Bn128Mul.execJvm(ByteString(input)).map(_.toArray)
      def ecPairing(input: Array[Byte]): Option[Boolean] = Some(true)
    resolve(None, Right(rejects)).warning.get should include("G + G")
    val warning = resolve(None, Right(holds)).warning.get
    warning should include("four pairs that do not")
    warning should include("outside the subgroup")
    (warning should not).include("G + G")
  }

  it should "accept the JVM code itself: the known answers are right" taggedAs (UnitTest, VMTest) in {
    val jvm = new Operations:
      def ecAdd(input: Array[Byte]): Option[Array[Byte]] = Bn128Add.execJvm(ByteString(input)).map(_.toArray)
      def ecMul(input: Array[Byte]): Option[Array[Byte]] = Bn128Mul.execJvm(ByteString(input)).map(_.toArray)
      def ecPairing(input: Array[Byte]): Option[Boolean] =
        Bn128Pairing.execJvm(ByteString(input)).map(_ == Bn128Pairing.positiveResult)
    resolve(Some("native"), Right(jvm)).warning shouldBe None
  }
