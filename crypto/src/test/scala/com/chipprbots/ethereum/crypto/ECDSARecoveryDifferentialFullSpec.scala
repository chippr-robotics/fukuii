package com.chipprbots.ethereum.crypto

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-870, the full run: the commit-gate suite's comparisons ([[ECDSARecoveryDifferentialSpec]]) at full counts, on
  * other seeds: 20,000 real signatures (60,000 recoveries), 10,000 random inputs, 2,000 x-coordinates with no curve
  * point and 2,000 r in [n, p). Tagged `DifferentialTest`: `testEssential` leaves it out (it takes minutes, the
  * reference being the slow four-multiplication code); `crypto / test` and `testComprehensive` run it. Locally: `sbt
  * "crypto / testOnly *ECDSARecoveryDifferentialFullSpec"`.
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
  }
