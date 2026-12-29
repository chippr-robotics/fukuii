package com.chipprbots.ethereum.crypto

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1069 on the node's classpath: the library is found in the crypto module's resources, as in the dist's `lib/` and
  * the assembly, loads there and passes its known-answer check.
  */
class Secp256k1BackendClasspathSpec extends AnyFlatSpec with Matchers:

  "libsecp256k1" should "load from the jar and pass its known-answer check on the node classpath" taggedAs (
    UnitTest
  ) in {
    info(s"recovery runs on ${Secp256k1Backend.description}")
    if !sys.env.get("FUKUII_NATIVE_CRYPTO_REQUIRED").contains("1") then
      assume(Secp256k1Backend.libraryStatus.isRight, "no native build: run cargo build --release in native/crypto")
    Secp256k1Backend.libraryStatus shouldBe Right(())
    Secp256k1Backend.knownAnswerCheck() shouldBe Right(())
  }
