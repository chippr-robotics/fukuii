package com.chipprbots.ethereum.stratum.share

import org.bouncycastle.util.encoders.Hex
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S4 (T042, research R-08): share difficulty units. A difficulty is a count of expected hashes and its target
  * ⌊2²⁵⁶ / d⌋, capped at 2²⁵⁶ − 1 so that d = 1 fits 32 bytes (forge's S4 defect: `workTarget` crops 2²⁵⁶ to 0); the
  * EthereumStratum/1.0.0 unit is `diff1Target / target`.
  */
class DifficultySpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:

  private val Two256 = BigInt(1) << 256
  private val Max256 = Two256 - 1

  // every size of difficulty: small, around 2^32 and 2^64, up to 2^256 - 1
  private val difficulties: Gen[BigInt] = Gen.oneOf(
    Gen.choose(1L, 1L << 20).map(BigInt(_)),
    Gen.choose(1L, Long.MaxValue).map(BigInt(_)),
    Gen
      .choose(1, 255)
      .flatMap(bits =>
        Gen.listOfN(32, Gen.choose(Byte.MinValue, Byte.MaxValue)).map { bytes =>
          (BigInt(1, bytes.toArray) >> (256 - bits)).max(1)
        }
      ),
    Gen.oneOf(BigInt(1), BigInt(2), BigInt(3), Max256, Max256 - 1, BigInt(1) << 128, (BigInt(1) << 128) + 1)
  )

  "target" should "be floor(2^256 / d) for d >= 2, and 2^256 - 1 for d = 1" taggedAs (UnitTest, ConsensusTest) in {
    forAll(difficulties, minSuccessful(2000)) { d =>
      val t = Difficulty.target(d)
      t shouldBe (if d == 1 then Max256 else Two256 / d)
      t should ((be >= BigInt(1)).and(be <= Max256))
    }
  }

  it should "fix the d = 1 crop: 32 bytes of 0xff, which every result meets, as 2^256 does" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Difficulty.targetBytes(1) shouldBe org.apache.pekko.util.ByteString(Array.fill[Byte](32)(-1))
    Difficulty.meets(Max256, 1) shouldBe true
    Difficulty.meets(BigInt(0), 1) shouldBe true
    Difficulty.targetBytes(2).toArray shouldBe Hex.decode("80" + "00" * 31)
    Difficulty.targetBytes(Max256).toArray shouldBe Hex.decode("00" * 31 + "01")
  }

  it should "give 32 bytes for every difficulty" taggedAs UnitTest in {
    forAll(difficulties, minSuccessful(500))(d => Difficulty.targetBytes(d).length shouldBe 32)
  }

  it should "refuse a difficulty below 1" taggedAs UnitTest in {
    an[IllegalArgumentException] should be thrownBy Difficulty.target(0)
    an[IllegalArgumentException] should be thrownBy Difficulty.target(-1)
  }

  "meets" should "split exactly at the target: result == target meets it, target + 1 does not" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    forAll(difficulties.suchThat(_ >= 2), minSuccessful(1000)) { d =>
      val t = Two256 / d
      Difficulty.meets(t, d) shouldBe true
      Difficulty.meets(t + 1, d) shouldBe false
    }
  }

  "difficultyOf" should "invert target: the same target back for every d, and d itself up to 2^128" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    forAll(difficulties, minSuccessful(2000)) { d =>
      val back = Difficulty.difficultyOf(Difficulty.target(d))
      Difficulty.target(back) shouldBe Difficulty.target(d)
      if d <= (BigInt(1) << 128) then back shouldBe d
    }
    Difficulty.difficultyOf(Difficulty.target(1)) shouldBe 1
    Difficulty.target(Difficulty.difficultyOf(Difficulty.target(Max256))) shouldBe BigInt(1)
  }

  "The EthereumStratum/1.0.0 unit" should "have diff1Target 0x00000000ffff and 52 zero hex digits" taggedAs UnitTest in {
    Difficulty.Diff1Target shouldBe BigInt("00000000ffff" + "0" * 52, 16)
    Difficulty.es1Of(Difficulty.Diff1Target) shouldBe 1.0
    Difficulty.targetOfEs1(1.0) shouldBe Difficulty.Diff1Target
    // one unit is about 2^32 hashes: 2^256 / diff1Target = 2^32 * 65536 / 65535
    Difficulty.difficultyOf(Difficulty.Diff1Target) shouldBe (BigInt(1) << 32) * 65536 / 65535
    // the worked value of the spec's default: initial-es1 = 8589934592 hashes is about 2 units
    Difficulty.es1Of(Difficulty.target(BigInt(8589934592L))) shouldBe 2.0 +- 0.0001
  }

  it should "give the targets of the external convention for D = 1, 2 and 0.5" taggedAs UnitTest in {
    // NiceHash's EthereumStratum_NiceHash_v1.0.0.txt ("diff1 target ... 0x00000000ffff0000000000000000000000000000000000000000000000000000")
    // and ethminer's getTargetFromDiff (libpoolprotocols, base 0x00000000ffff0000...0000 divided by the difficulty):
    // the target of difficulty D is that base / D, as 64 hex digits
    def hex64(t: BigInt) = t.toString(16).reverse.padTo(64, '0').reverse
    hex64(Difficulty.targetOfEs1(1.0)) shouldBe "00000000ffff" + "0" * 52
    hex64(Difficulty.targetOfEs1(2.0)) shouldBe "000000007fff8" + "0" * 51
    hex64(Difficulty.targetOfEs1(0.5)) shouldBe "00000001fffe" + "0" * 52
    // and a job at those difficulties (in hashes) is sent a D whose target is not easier than the node's
    Seq(1.0, 2.0, 0.5).foreach { d =>
      val hashes = Difficulty.difficultyOf(Difficulty.targetOfEs1(d))
      Difficulty.targetOfEs1(Difficulty.es1Wire(hashes)) should be <= Difficulty.target(hashes)
      Difficulty.es1Wire(hashes) shouldBe d +- d * 1e-9
    }
  }

  it should "round-trip a NiceHash difficulty within one unit in the last place, the node's target never easier" taggedAs UnitTest in {
    val es1s = Gen.oneOf(
      Gen.choose(1e-6, 1.0),
      Gen.choose(1.0, 1e6),
      Gen.choose(1e6, 1e15),
      Gen.oneOf(0.5, 1.0, 2.0, 4.0, 1000.0)
    )
    forAll(es1s, minSuccessful(2000)) { es1 =>
      val t = Difficulty.targetOfEs1(es1)
      // conservative: the exact quotient rounded down
      val mc = new java.math.MathContext(200)
      val exact = new BigDecimal(new java.math.BigDecimal(Difficulty.Diff1Target.bigInteger), mc) /
        new BigDecimal(new java.math.BigDecimal(es1), mc)
      BigDecimal(t) should be <= exact
      math.abs(Difficulty.es1Of(t) - es1) should be <= math.ulp(es1)
    }
  }

  it should "send a NiceHash difficulty whose target is never easier than the node's (es1Wire, S5)" taggedAs UnitTest in {
    forAll(difficulties, minSuccessful(3000)) { d =>
      val es1 = Difficulty.es1Wire(d)
      val minerTarget = Difficulty.targetOfEs1(es1)
      minerTarget should be <= Difficulty.target(d)
      // raised from the nearest double by a few units in the last place at most
      math.abs(es1 - Difficulty.es1Of(Difficulty.target(d))) should be <= 4 * math.ulp(es1)
    }
    // d= in NiceHash units back to hashes: within the rounding of the target
    Difficulty.fromEs1(1.0) shouldBe Difficulty.difficultyOf(Difficulty.Diff1Target)
    Difficulty.fromEs1(Difficulty.es1Wire(BigInt(8589934592L))) shouldBe BigInt(8589934592L)
  }

  it should "round-trip an integer target through the double within one part in 2^50" taggedAs UnitTest in {
    forAll(difficulties.suchThat(d => d >= (BigInt(1) << 20) && d <= (BigInt(1) << 200)), minSuccessful(2000)) { d =>
      val t = Difficulty.target(d)
      val back = Difficulty.targetOfEs1(Difficulty.es1Of(t))
      ((back - t).abs * (BigInt(1) << 50) <= t) shouldBe true
    }
  }
