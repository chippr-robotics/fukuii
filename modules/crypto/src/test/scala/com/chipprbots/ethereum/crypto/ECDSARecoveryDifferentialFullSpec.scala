package com.chipprbots.ethereum.crypto

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-870 and B-1058, the full run: the commit-gate suite's comparisons ([[ECDSARecoveryDifferentialSpec]]) at full
  * counts, on other seeds: 20,000 real signatures (60,000 recoveries), 10,000 random inputs, 2,000 x-coordinates with
  * no curve point and 2,000 r in [n, p), then the edge grid, the vectors and the limb edges: about 121,000 cases, each
  * run through the production path and both references. The last test times the production path against
  * [[ECDSARecoveryDifferential.B870]] (the generic curve) on the same signatures and reports both, asserting nothing
  * about time. Tagged `DifferentialTest`: `testEssential` leaves it out (it takes minutes, the pre-B-870 reference
  * being the slow four-multiplication code); `crypto / test` and `testComprehensive` run it. Locally: `sbt "crypto /
  * testOnly *ECDSARecoveryDifferentialFullSpec"`.
  */
class ECDSARecoveryDifferentialFullSpec extends AnyFlatSpec with Matchers:
  import ECDSARecoveryDifferential.*

  private def check(name: String, outcome: => Outcome, minRecovered: Int): Unit =
    val start = System.nanoTime()
    val result = outcome
    info(
      f"$name: ${result.cases}%,d cases, ${result.recovered}%,d recovered, ${(System.nanoTime() - start) / 1e9}%.1f s"
    )
    withClue(result.mismatches.mkString("\n  ", "\n  ", "\n")) {
      result.mismatches shouldBe empty
    }
    result.recovered should be >= minRecovered

  "public-key recovery" should "match the pre-B-870 code on 20,000 real signatures, both v and the high-s twin" taggedAs (
    DifferentialTest,
    CryptoTest
  ) in {
    check("signatures", compare(validSignatures(seed = 8700L, count = 20_000)), minRecovered = 3 * 20_000)
  }

  it should "match the pre-B-870 code on 10,000 random (r, s, hash, v)" taggedAs (DifferentialTest, CryptoTest) in {
    check("random", compare(randomTriples(seed = 8710L, count = 10_000)), minRecovered = 4_000)
  }

  it should "give None, as before, for 2,000 x-coordinates with no curve point" taggedAs (
    DifferentialTest,
    CryptoTest
  ) in {
    check("no point", compare(noPointXs(seed = 8720L, count = 2_000)), minRecovered = 0)
  }

  it should "match the pre-B-870 code for 2,000 r in [n, p)" taggedAs (DifferentialTest, CryptoTest) in {
    check("r in [n, p)", compare(aboveN(seed = 8730L, count = 2_000)), minRecovered = 2_000)
  }

  it should "match the pre-B-870 code on the edge grid and the repository's vectors" taggedAs (
    DifferentialTest,
    CryptoTest
  ) in {
    check("edge grid", compare(edgeGrid), minRecovered = 1_000)
    check("vectors", compare(repoVectors), minRecovered = 4)
    check("limb edges", compare(limbEdges), minRecovered = 384)
  }

  it should "report custom-curve recovery time against the generic curve (B-1058, not asserted)" taggedAs (
    DifferentialTest,
    CryptoTest
  ) in {
    // Real signatures as signed (the sender-recovery case), materialised so signing is not timed.
    val cases = validSignatures(seed = 10580L, count = 4_000).filter(_.label.endsWith("(as signed)")).toVector
    def run(f: Case => Option[String]): (Long, Int) =
      val start = System.nanoTime()
      var recovered = 0
      cases.foreach(c => if f(c).isDefined then recovered += 1)
      (System.nanoTime() - start, recovered)
    // Warm both paths up (JIT) before timing, then time each twice, interleaved, and keep the faster run of each.
    run(current); run(b870); run(current); run(b870)
    val (custom1, customRecovered) = run(current)
    val (generic1, genericRecovered) = run(b870)
    val (custom2, _) = run(current)
    val (generic2, _) = run(b870)
    val (custom, generic) = (math.min(custom1, custom2), math.min(generic1, generic2))
    info(
      f"[B-1058] ${cases.size}%,d recoveries: custom curve ${custom / 1e3 / cases.size}%.1f us each, generic curve " +
        f"${generic / 1e3 / cases.size}%.1f us each, ${generic.toDouble / custom}%.2fx"
    )
    customRecovered shouldBe cases.size
    genericRecovered shouldBe cases.size
  }
