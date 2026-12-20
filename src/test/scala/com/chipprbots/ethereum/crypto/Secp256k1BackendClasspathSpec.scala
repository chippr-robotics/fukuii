package com.chipprbots.ethereum.crypto

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1064 on the node's classpath. The crypto module's tests resolve JNA 5.12.1 (what Besu's POM asks for); the node
  * resolves 5.19.1, which the dist's `lib/` and the assembly ship. This runs on the root's test classpath, the same
  * jars as the dist, so it checks that libsecp256k1 loads and passes its known-answer check under the evicted JNA.
  */
class Secp256k1BackendClasspathSpec extends AnyFlatSpec with Matchers:

  "libsecp256k1" should "load and pass its known-answer check on the node classpath (the evicted JNA)" taggedAs (
    UnitTest
  ) in {
    val osName = sys.props.getOrElse("os.name", "")
    val osArch = sys.props.getOrElse("os.arch", "")
    // Native implements the Version interface, whose VERSION constant Scala cannot name through Native: read it by
    // reflection (getField sees inherited interface fields).
    val jnaVersion = String.valueOf(classOf[com.sun.jna.Native].getField("VERSION").get(null))
    info(s"$osName $osArch, JNA $jnaVersion: recovery runs on ${Secp256k1Backend.description}")
    assume(Secp256k1Backend.platformShipped(osName, osArch), s"no native build for $osName $osArch")
    Secp256k1Backend.libraryStatus shouldBe Right(())
    Secp256k1Backend.knownAnswerCheck() shouldBe Right(())
  }
