package com.chipprbots.ethereum.crypto

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-870 and B-1058, the commit-gate subset: public-key recovery gives the pre-B-870 result and the B-870 result on the
  * generic curve on every edge input, on the repository's vectors, and on a seeded sample of signatures and random
  * inputs. `ECDSARecoveryDifferentialFullSpec` runs the full counts. See [[ECDSARecoveryDifferential]].
  */
class ECDSARecoveryDifferentialSpec extends AnyFlatSpec with Matchers:
  import ECDSARecoveryDifferential.*

  private def check(outcome: Outcome, minRecovered: Int): Unit =
    info(s"${outcome.cases} cases, ${outcome.recovered} recovered a key")
    withClue(outcome.mismatches.mkString("\n  ", "\n  ", "\n")) {
      outcome.mismatches shouldBe empty
    }
    outcome.recovered should be >= minRecovered

  "public-key recovery" should "match the pre-B-870 code on every edge input of r, s, hash and v" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    // Some combinations recover a key (r = 1, Gx, n + 1, n - 2 with s and hash not cancelling); the grid is not all None.
    check(compare(edgeGrid), minRecovered = 1_000)
  }

  it should "match both references at 32-bit limb boundaries and just below p (B-1058)" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    // The 8 x-coordinates below p have curve points, so at least their 8 * 4 * 6 * 2 = 384 cases recover a key.
    check(compare(limbEdges), minRecovered = 384)
  }

  it should "match the pre-B-870 code on the repository's ECRECOVER and ECDSASignatureSpec vectors" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    check(compare(repoVectors), minRecovered = 4)
  }

  it should "match the pre-B-870 code on seeded real signatures, both v and the high-s twin" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    check(compare(validSignatures(seed = 870L, count = 600)), minRecovered = 3 * 600)
  }

  it should "match the pre-B-870 code on seeded random (r, s, hash, v)" taggedAs (UnitTest, CryptoTest) in {
    check(compare(randomTriples(seed = 871L, count = 600)), minRecovered = 200)
  }

  it should "give None, as before, for x-coordinates with no curve point" taggedAs (UnitTest, CryptoTest) in {
    val outcome = compare(noPointXs(seed = 872L, count = 300))
    check(outcome, minRecovered = 0)
    outcome.recovered shouldBe 0
  }

  it should "match the pre-B-870 code for r in [n, p), where it keeps using x = r" taggedAs (UnitTest, CryptoTest) in {
    check(compare(aboveN(seed = 873L, count = 150)), minRecovered = 150)
  }
