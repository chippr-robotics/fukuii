package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.util.Random

import org.bouncycastle.util.encoders.Hex
import org.hyperledger.besu.nativelib.gnark.LibGnarkEIP196
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.zksnark.Bn254Native

/** B-872: BN254 on arkworks (`native/crypto`) against the JVM precompiles and gnark, which geth, Besu and Erigon run.
  * All three must give the same bytes, or all three must reject. gnark's status is compared as accept or reject only.
  *
  * The library is the one the node loads (`NativeCrypto`). Without a build for this platform the suite is cancelled, or
  * fails with `FUKUII_NATIVE_CRYPTO_REQUIRED=1`, as in CI.
  *
  * The points are made here with BigInt arithmetic, the twist points outside the subgroup among them, so no library
  * under test decides which class an input belongs to.
  */
class Bn254NativeDifferentialSpec extends AnyFlatSpec with Matchers:

  private val P = BigInt("21888242871839275222246405745257275088696311157297823662689037894645226208583")
  private val R = BigInt("21888242871839275222246405745257275088548364400416034343698204186575808495617")

  private lazy val native: Bn254Native =
    if !sys.env.get("FUKUII_NATIVE_CRYPTO_REQUIRED").contains("1") then
      assume(Bn254Native.library.isRight, "no native build: run cargo build --release in native/crypto")
    assert(LibGnarkEIP196.ENABLED, "gnark did not load")
    Bn254Native.library.fold(fail(_), identity)

  // ── Inputs ──────────────────────────────────────────────────────────────────────────────────────────────────────────

  private def word(x: BigInt): Array[Byte] =
    val bytes = x.toByteArray.dropWhile(_ == 0)
    new Array[Byte](32 - bytes.length) ++ bytes

  private def inverse(x: BigInt): BigInt = x.modInverse(P)
  private def isSquare(x: BigInt): Boolean = x.mod(P) == 0 || x.modPow((P - 1) / 2, P) == 1
  private def root(x: BigInt): BigInt = x.modPow((P + 1) / 4, P) // P = 3 mod 4

  /** re + im * i */
  private case class F2(re: BigInt, im: BigInt):
    def *(o: F2): F2 = F2((re * o.re - im * o.im).mod(P), (re * o.im + im * o.re).mod(P))
    def +(o: F2): F2 = F2((re + o.re).mod(P), (im + o.im).mod(P))
    def bytes: Array[Byte] = word(im) ++ word(re)

  private val TwistB = F2((27 * inverse(82)).mod(P), (-3 * inverse(82)).mod(P)) // 3 / (9 + i)

  private def root(a: F2): Option[F2] =
    val norm = (a.re * a.re + a.im * a.im).mod(P)
    if a.im == 0 || !isSquare(norm) then None
    else
      val half = inverse(2)
      val s = root(norm)
      Seq((a.re + s) * half, (a.re - s) * half).map(_.mod(P)).find(t => t != 0 && isSquare(t)).map { t =>
        val re = root(t)
        F2(re, (a.im * inverse(2 * re)).mod(P))
      }

  /** A point of the twist with a random x. The twist's order is r times a 254-bit cofactor, so it is outside the
    * subgroup (but for a chance of about 2^-254).
    */
  private def outsideSubgroup(rnd: Random): Array[Byte] =
    Iterator
      .continually(F2(BigInt(256, rnd).mod(P), BigInt(256, rnd).mod(P)))
      .flatMap(x => root(x * x * x + TwistB).map(y => x.bytes ++ y.bytes))
      .next()

  private val G1Generator: Array[Byte] = word(1) ++ word(2)
  private val Infinity1 = new Array[Byte](64)
  private val Infinity2 = new Array[Byte](128)

  private val G2Generator: Array[Byte] = F2(
    BigInt("10857046999023057135944570762232829481370756359578518086990519993285655852781"),
    BigInt("11559732032986387107991004021392285783925812861821192530917403151452391805634")
  ).bytes ++ F2(
    BigInt("8495653923123431417604973247489272438418190587263600148770280649306958101930"),
    BigInt("4082367875863433681332203403145435568316851327593401208105741076214120093531")
  ).bytes

  private def negate(p: Array[Byte]): Array[Byte] = p.take(32) ++ word((P - BigInt(1, p.drop(32))).mod(P))

  private def scalar(rnd: Random): BigInt = rnd.nextInt(8) match
    case 0 => BigInt(rnd.nextInt(4))
    case 1 => R - 2 + rnd.nextInt(5)
    case 2 => (BigInt(1) << 256) - 1 - rnd.nextInt(3)
    case 3 => BigInt(1) << rnd.nextInt(256)
    case _ => BigInt(256, rnd)

  /** G1 times a random scalar, by gnark: every input is given to all three, so who makes the points does not matter. */
  private def g1(rnd: Random): Array[Byte] =
    gnark(LibGnarkEIP196.EIP196_MUL_OPERATION_RAW_VALUE, G1Generator ++ word(BigInt(250, rnd) + 1), 64).get

  private def g2(rnd: Random): Array[Byte] = g2(BigInt(250, rnd) + 1)

  private def g2(k: BigInt): Array[Byte] =
    import com.chipprbots.ethereum.crypto.zksnark.BN128Fp2
    def part(i: Int) = ByteString(G2Generator.slice(32 * i, 32 * (i + 1)))
    val q = BN128Fp2.createPoint(part(1), part(0), part(3), part(2)).get
    val a = BN128Fp2.toAffineCoordinates(BN128Fp2.mul(q, k))
    F2(a.x.a.inner, a.x.b.inner).bytes ++ F2(a.y.a.inner, a.y.b.inner).bytes

  /** A valid encoding made wrong, or left alone: a flipped bit, a coordinate at or above the modulus, a zeroed word. */
  private def spoil(rnd: Random, bytes: Array[Byte]): Array[Byte] =
    val b = bytes.clone
    val at = 32 * rnd.nextInt(b.length / 32)
    def put(w: Array[Byte]): Unit = System.arraycopy(w, 0, b, at, 32)
    rnd.nextInt(6) match
      case 0 => val i = rnd.nextInt(b.length); b(i) = (b(i) ^ (1 << rnd.nextInt(8))).toByte
      case 1 => put(word(BigInt(1, b.slice(at, at + 32)) + P))
      case 2 => put(word(P + rnd.nextInt(2)))
      case 3 => put(new Array[Byte](32))
      case 4 => put(Array.fill(32)(0xff.toByte))
      case _ => put(word(P - 1))
    b

  // ── The three implementations ───────────────────────────────────────────────────────────────────────────────────────

  private def gnark(op: Byte, input: Array[Byte], size: Int): Option[Array[Byte]] =
    val out = new Array[Byte](size)
    Option.when(LibGnarkEIP196.eip196_perform_operation(op, input, input.length, out) == 0)(out)

  private def hex(r: Option[Array[Byte]]): String = r.fold("rejected")(_.map(b => f"$b%02x").mkString)

  /** Runs one input through the implementations given; the common result. */
  private def same(what: String, input: Array[Byte])(results: (String, Option[Array[Byte]])*): Option[Array[Byte]] =
    val shown = results.map((name, r) => name -> hex(r))
    withClue(s"$what of ${hex(Some(input))}: $shown\n")(shown.map(_._2).distinct should have size 1)
    results.head._2

  private def add(input: Array[Byte], jvm: Boolean): Option[Array[Byte]] =
    same("ecAdd", input)(
      Seq(
        "arkworks" -> native.ecAdd(input),
        "gnark" -> gnark(LibGnarkEIP196.EIP196_ADD_OPERATION_RAW_VALUE, input, 64)
      ) ++ Option.when(jvm)("jvm" -> PrecompiledContracts.Bn128Add.execJvm(ByteString(input)).map(_.toArray))*
    )

  private def mul(input: Array[Byte], jvm: Boolean): Option[Array[Byte]] =
    same("ecMul", input)(
      Seq(
        "arkworks" -> native.ecMul(input),
        "gnark" -> gnark(LibGnarkEIP196.EIP196_MUL_OPERATION_RAW_VALUE, input, 64)
      ) ++ Option.when(jvm)("jvm" -> PrecompiledContracts.Bn128Mul.execJvm(ByteString(input)).map(_.toArray))*
    )

  private def pairing(input: Array[Byte], jvm: Boolean = true): Option[Boolean] =
    same("ecPairing", input)(
      Seq(
        "arkworks" -> native.ecPairing(input).map(holds => word(if holds then 1 else 0)),
        "gnark" -> gnark(LibGnarkEIP196.EIP196_PAIR_OPERATION_RAW_VALUE, input, 32)
      ) ++ Option.when(jvm)("jvm" -> PrecompiledContracts.Bn128Pairing.execJvm(ByteString(input)).map(_.toArray))*
    ).map(_.last == 1)

  // ── Checks ──────────────────────────────────────────────────────────────────────────────────────────────────────────

  "BN254 on arkworks" should "add as the JVM and gnark do" in {
    val rnd = new Random(872)
    var rejected = 0
    for i <- 0 until 20_000 do
      val a = g1(rnd)
      val b = rnd.nextInt(6) match
        case 0 => a
        case 1 => negate(a)
        case 2 => Infinity1
        case _ => g1(rnd)
      val valid = a ++ b
      val input = if rnd.nextInt(3) == 0 then spoil(rnd, valid) else valid
      if add(input, jvm = i < 4_000).isEmpty then rejected += 1
    info(s"20000 inputs, $rejected rejected by all")
    rejected should ((be > 1_000).and(be < 19_000))
  }

  it should "multiply as the JVM and gnark do" in {
    val rnd = new Random(873)
    var rejected = 0
    for i <- 0 until 20_000 do
      val p = if rnd.nextInt(20) == 0 then Infinity1 else g1(rnd)
      val input = (if rnd.nextInt(4) == 0 then spoil(rnd, p) else p) ++ word(scalar(rnd))
      if mul(input, jvm = i < 1_500).isEmpty then rejected += 1
    info(s"20000 inputs, $rejected rejected by all")
    rejected should ((be > 1_000).and(be < 19_000))
  }

  it should "check pairings as the JVM and gnark do" in {
    val rnd = new Random(874)
    val outcomes = scala.collection.mutable.Map.empty[Option[Boolean], Int].withDefaultValue(0)
    val twists = Vector.fill(24)(g2(rnd))
    for i <- 0 until 2_000 do
      val (p, q) = (g1(rnd), twists(rnd.nextInt(twists.size)))
      val cancelling = Seq(p ++ q, negate(p) ++ q)
      val extra = rnd.nextInt(6) match
        case 0 => Seq(Infinity1 ++ q)
        case 1 => Seq(p ++ Infinity2)
        case 2 => Seq(Infinity1 ++ Infinity2)
        case 3 => Seq(g1(rnd) ++ twists(rnd.nextInt(twists.size)))
        case _ => Nil
      val pairs = rnd.shuffle(cancelling ++ extra)
      val spoiled =
        if rnd.nextInt(3) == 0 then pairs.updated(rnd.nextInt(pairs.size), spoil(rnd, pairs.head)) else pairs
      outcomes(pairing(spoiled.flatten.toArray, jvm = i < 150)) += 1
    info(outcomes.toString)
    outcomes.keySet shouldBe Set(None, Some(true), Some(false))
  }

  it should "reject a G2 point outside the subgroup, also beside a point at infinity" in {
    val rnd = new Random(875)
    for i <- 0 until 200 do
      val q = outsideSubgroup(rnd)
      val g1Point = if i % 2 == 0 then Infinity1 else g1(rnd)
      val input = if i % 4 < 2 then g1Point ++ q else G1Generator ++ G2Generator ++ g1Point ++ q
      pairing(input, jvm = i < 60) shouldBe None
  }

  it should "check four to three hundred pairs with different G2 points" in {
    val rnd = new Random(877)
    for (n, jvm) <- Seq(4 -> true, 5 -> true, 8 -> true, 9 -> true, 17 -> true, 64 -> false, 300 -> false) do
      // n - 1 pairs (a_i G, Q_i) and one that cancels them all: every Q_i is b_i times the generator
      val as = Seq.fill(n - 1)(BigInt(200, rnd) + 1)
      val bs = Seq.fill(n - 1)(BigInt(200, rnd) + 1)
      def times(k: BigInt) = gnark(LibGnarkEIP196.EIP196_MUL_OPERATION_RAW_VALUE, G1Generator ++ word(k), 64).get
      val sum = as.zip(bs).map(_ * _).sum.mod(R)
      val cancelling = as.zip(bs).map((a, b) => times(a) ++ g2(b)) :+ (times(R - sum) ++ G2Generator)
      withClue(s"$n pairs: ") {
        pairing(rnd.shuffle(cancelling).flatten.toArray, jvm) shouldBe Some(true)
        pairing(cancelling.tail.flatten.toArray, jvm) shouldBe Some(false)
        pairing((cancelling.init :+ (Infinity1 ++ outsideSubgroup(rnd))).flatten.toArray, jvm) shouldBe None
      }
  }

  // Points of small order on the twist, from big-integer arithmetic outside this repository: the shapes a subgroup
  // check that uses an endomorphism is most likely to get wrong. One for each small prime factor of the cofactor.
  it should "reject the twist's points of small order" in {
    val points = Seq(
      10069L -> ("1f1939a35248c05963dc28c492bd5496d0ee07203ed62a4646610343b7f519d1163b1e6d53c2b9384d7a50f52db7a5f3089a85d87695f7b4f0dfb367204e3d74" +
        "05b7ee9fa25c610b779f046afe61bc518aac03cdfed3a82e1851d413bf4e56e120616720904c4e3ec2056718d1a8fd28cb3978424461aec3ed1ee4534b60ca11"),
      5864401L -> ("2f42ffc4baed89b71b752e0be813e0a1a9ad5e93ee9f72528373e52e65a3389629e8610c8789308c1c0ca7ee0cc0e07fbf63903d0dba55b477fc0733c50f5bce" +
        "0582249d607fe0231130699b772c7a729348e80c1aeb3733c3a989188cb4dfdf25554c4c7c5d2f90f95408d1c70fc38319b4949b62fac6145d3614cebb30be04"),
      1875725156269L -> ("1fe1575c5f22ca7916b4f55d054f241b9ecd88176d37bba79efbb7750baadfc21725f6e9ef1bb1a6777d4be1cb5abbd9f7a0d493ae9e85b5ae7db8bd63b007bf" +
        "0d7be994c70d20fa62ee6442fcb48f6d3da9d1271fdabbd306617611f5e5431d05bb8566ae99a0fa78081c96a06255e454ce55469adee9e71607880e073e5c42")
    )
    for
      (order, hexadecimal) <- points
      g1Point <- Seq(Infinity1, G1Generator)
    do withClue(s"order $order: ")(pairing(g1Point ++ Hex.decode(hexadecimal)) shouldBe None)
  }

  it should "accept no pairs and reject a cut pair" in {
    pairing(Array.emptyByteArray) shouldBe Some(true)
    for n <- Seq(1, 64, 191, 193, 383) do pairing(new Array[Byte](n)) shouldBe None
  }

  it should "give the same results from many threads" in {
    val inputs =
      val rnd = new Random(876); Vector.fill(64)(g1(rnd) ++ word(scalar(rnd)))
    val expected = inputs.map(i => hex(native.ecMul(i)))
    val pairs = Vector(G1Generator ++ G2Generator ++ negate(G1Generator) ++ G2Generator, G1Generator ++ G2Generator)
    val threads = Vector.tabulate(4)(t =>
      java.util.concurrent.CompletableFuture.supplyAsync(() =>
        (0 until 1_000).forall { i =>
          hex(native.ecMul(inputs((i + t) % 64))) == expected((i + t) % 64) &&
          native.ecAdd(G1Generator ++ negate(G1Generator)).exists(_.sameElements(Infinity1)) &&
          (i % 4 != 0 || native.ecPairing(pairs(i / 4 % 2)).contains(i / 4 % 2 == 0))
        }
      )
    )
    threads.map(_.join()) should contain only true
  }
