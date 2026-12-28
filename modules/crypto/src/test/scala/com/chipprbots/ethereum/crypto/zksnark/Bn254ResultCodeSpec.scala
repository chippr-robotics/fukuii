package com.chipprbots.ethereum.crypto.zksnark

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.NativeCrypto
import com.chipprbots.ethereum.testing.Tags.*

/** B-872: the line between an input the precompile rejects and a library that failed. */
class Bn254ResultCodeSpec extends AnyFlatSpec with Matchers:

  "A BN254 result code" should "reject the input for 1 to 4 only, and be a failure for anything else but 0" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    Bn254Native.accepted("f", 0) shouldBe true
    (1 to 4).map(Bn254Native.accepted("f", _)) should contain only false
    for code <- Seq(-1, 5, Int.MinValue, Int.MaxValue) do
      a[NativeCrypto.Fault] should be thrownBy Bn254Native.accepted("f", code)
  }
