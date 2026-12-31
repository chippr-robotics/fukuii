package com.chipprbots.ethereum

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** The check on the trusted setup file that runs before the native loader reads it. */
class KzgTrustedSetupFormatSpec extends AnyFunSuite with Matchers:

  test("the shipped trusted setup is taken", UnitTest, CryptoTest) {
    Fukuii.kzgTrustedSetupIsValid("/trusted_setup.txt") shouldBe true
  }

  test("a truncated or missing trusted setup is refused", UnitTest, CryptoTest) {
    Fukuii.kzgTrustedSetupIsValid("/kzg/truncated_trusted_setup.txt") shouldBe false
    Fukuii.kzgTrustedSetupIsValid("/kzg/no_such_file.txt") shouldBe false
  }
